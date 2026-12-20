#!/usr/bin/env python3
"""Persistent Studio video-matting worker (SAM 2.1 + MatAnyone) for PocketCraft.

Protocol (identical to PocketCraft's DesktopAiSegmenter binary pipe):
  - Reads frames from stdin: big-endian int32 (width, height) followed by
    `width * height * 3` raw uint8 RGB bytes.
  - Writes alpha masks to stdout: `width * height` raw uint8 bytes (0 = bg, 255 = fg).

CRITICAL: `stdout` is strictly binary mask data! All status logs and third-party
warnings are routed to `stderr` so nothing can corrupt the frame stream.
"""

from __future__ import annotations

import argparse
import json
import os
import struct
import sys
from pathlib import Path

# Configure PyTorch/Ultralytics before importing heavy ML libraries.
os.environ.setdefault("PYTORCH_ENABLE_MPS_FALLBACK", "1")
os.environ.setdefault("YOLO_VERBOSE", "False")
os.environ.setdefault("TQDM_DISABLE", "1")

# Reserve raw binary stdout exclusively for alpha frames, then redirect sys.stdout
# to stderr so library prints (Ultralytics, Hugging Face, PyTorch) stay out of the pipe.
RAW_STDIN = sys.stdin.buffer
RAW_STDOUT = sys.stdout.buffer
sys.stdout = sys.stderr

import cv2
import numpy as np
import torch
import torch.nn.functional as F


def log(msg: str) -> None:
    """Write diagnostic output strictly to stderr."""
    print(f"[matanyone-worker] {msg}", file=sys.stderr, flush=True)


def pick_device(requested: str) -> torch.device:
    """Pick MPS (Apple Silicon), CUDA (NVIDIA), or CPU cleanly."""
    req = requested.lower().strip()
    if req == "auto":
        if torch.backends.mps.is_available():
            return torch.device("mps")
        if torch.cuda.is_available():
            return torch.device("cuda")
        return torch.device("cpu")
    if req == "mps" and torch.backends.mps.is_available():
        return torch.device("mps")
    if req == "cuda" and torch.cuda.is_available():
        return torch.device("cuda")
    return torch.device("cpu")


def read_exact(stream, n: int) -> bytes | None:
    """Read exactly `n` bytes from `stream`, returning None cleanly on EOF."""
    chunks: list[bytes] = []
    remaining = n
    while remaining > 0:
        part = stream.read(remaining)
        if not part:
            return None
        chunks.append(part)
        remaining -= len(part)
    return b"".join(chunks)


def fill_small_holes(mask_bin: np.ndarray, max_hole_area: int = 4000) -> np.ndarray:
    """Fill small interior holes caused by dark hair or clothing folds without sealing real gaps."""
    inv = cv2.bitwise_not(mask_bin)
    num_labels, cc, stats, _ = cv2.connectedComponentsWithStats(inv, connectivity=8)
    filled = mask_bin.copy()
    h, w = mask_bin.shape
    for lbl in range(1, num_labels):
        x, y, bw, bh, area = stats[lbl]
        touches_border = (x == 0 or y == 0 or (x + bw) >= w or (y + bh) >= h)
        if not touches_border and area <= max_hole_area:
            filled[cc == lbl] = 255
    return filled


def keep_significant_components(mask_bin: np.ndarray, min_area: int = 400) -> np.ndarray:
    """Drop tiny isolated speckles while preserving real hands/instruments."""
    num_labels, cc, stats, _ = cv2.connectedComponentsWithStats(mask_bin, connectivity=8)
    cleaned = np.zeros_like(mask_bin)
    for lbl in range(1, num_labels):
        if stats[lbl, cv2.CC_STAT_AREA] >= min_area:
            cleaned[cc == lbl] = 255
    return cleaned


def parse_points(points_json: str, w: int, h: int) -> tuple[list[list[int]], list[int]]:
    """Convert normalized JSON points (`[{x, y, positive}, ...]`) to pixel coordinates."""
    if not points_json.strip():
        return [], []
    data = json.loads(points_json)
    pts: list[list[int]] = []
    lbls: list[int] = []
    for entry in data:
        px = int(round(max(0.0, min(1.0, float(entry["x"]))) * (w - 1)))
        py = int(round(max(0.0, min(1.0, float(entry["y"]))) * (h - 1)))
        pts.append([px, py])
        lbls.append(1 if entry.get("positive", True) else 0)
    return pts, lbls


def build_sam_mask(sam_model, rgb: np.ndarray, pts: list[list[int]], lbls: list[int]) -> np.ndarray | None:
    """Run SAM 2.1 on CPU (fast for 1 frame, avoids MPS dynamic-shape issues)."""
    h, w = rgb.shape[:2]
    bgr = cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR)
    results = sam_model(bgr, points=[pts], labels=[lbls], device="cpu", verbose=False)
    if not results or results[0].masks is None or results[0].masks.data.shape[0] == 0:
        return None
    mask_f = results[0].masks.data[0].cpu().numpy()
    if mask_f.shape != (h, w):
        mask_f = cv2.resize(mask_f, (w, h), interpolation=cv2.INTER_NEAREST)
    return (mask_f > 0.5).astype(np.uint8) * 255


def build_seed_mask(rgb: np.ndarray, points_json: str, models_dir: Path) -> np.ndarray:
    """Create the binary Frame-0 foreground seed mask (0/255) for MatAnyone.

    - If the user passed positive prompt points via `--points-json`, run SAM 2.1 directly.
    - Otherwise run automatic zero-click detection: YOLO11n-seg finds all people in the frame
      and any overlapping/held foreground objects, then SAM 2.1 refines the union with interior
      positive points and corner negative points (falling back to YOLO mask or rembg if needed).
    """
    h, w = rgb.shape[:2]
    models_dir.mkdir(parents=True, exist_ok=True)
    sam_weights = models_dir / "sam2.1_b.pt"
    yolo_weights = models_dir / "yolo11n-seg.pt"

    from ultralytics import SAM, YOLO

    pts, lbls = parse_points(points_json, w, h)
    if any(l == 1 for l in lbls):
        log(f"Seeding SAM 2.1 with {len(pts)} user point(s) ({sum(lbls)} positive)...")
        sam = SAM(str(sam_weights))
        mask = build_sam_mask(sam, rgb, pts, lbls)
        if mask is not None and np.count_nonzero(mask) > 0:
            mask = fill_small_holes(keep_significant_components(mask))
            log(f"Seed mask ready (foreground={100.0 * np.count_nonzero(mask) / mask.size:.1f}%)")
            return mask
        log("User-point SAM mask was empty; falling back to automatic detection.")

    log("Seeding automatically via YOLO11n-seg + SAM 2.1...")
    bgr = cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR)
    yolo = YOLO(str(yolo_weights))
    # Class 0 = person; include common handheld/stage props near the person.
    det = yolo(bgr, classes=[0], conf=0.28, device="cpu", verbose=False)
    yolo_union = np.zeros((h, w), dtype=np.uint8)
    person_boxes: list[tuple[int, int, int, int]] = []

    if det and det[0].masks is not None and det[0].boxes is not None:
        mdata = det[0].masks.data.cpu().numpy()
        boxes = det[0].boxes.xyxy.cpu().numpy()
        for idx in range(mdata.shape[0]):
            m = mdata[idx]
            if m.shape != (h, w):
                m = cv2.resize(m, (w, h), interpolation=cv2.INTER_NEAREST)
            yolo_union[m > 0.5] = 255
            x0, y0, x1, y1 = [int(round(v)) for v in boxes[idx]]
            person_boxes.append((x0, y0, x1, y1))

    if np.count_nonzero(yolo_union) > 0:
        # Sample up to 3 interior positive points per detected person so SAM 2.1 refines
        # hair, hands, and held instruments (e.g. guitars) while corner points reject walls.
        auto_pts: list[list[int]] = []
        auto_lbls: list[int] = []
        for (x0, y0, x1, y1) in person_boxes:
            cx = (x0 + x1) // 2
            for frac in (0.22, 0.48, 0.72):
                py = int(round(y0 + (y1 - y0) * frac))
                if 0 <= py < h and 0 <= cx < w and yolo_union[py, cx] > 0:
                    auto_pts.append([cx, py])
                    auto_lbls.append(1)

        # Add border/corner negative points only where YOLO did NOT detect a person.
        for (nx, ny) in [(16, 16), (w - 17, 16), (16, h // 4), (w - 17, h // 4)]:
            if yolo_union[ny, nx] == 0:
                auto_pts.append([nx, ny])
                auto_lbls.append(0)

        if any(l == 1 for l in auto_lbls):
            try:
                sam = SAM(str(sam_weights))
                refined = build_sam_mask(sam, rgb, auto_pts, auto_lbls)
                if refined is not None and np.count_nonzero(refined) > 0:
                    refined = fill_small_holes(keep_significant_components(refined))
                    log(f"Auto SAM seed ready (foreground={100.0 * np.count_nonzero(refined) / refined.size:.1f}%)")
                    return refined
            except Exception as exc:
                log(f"SAM refinement failed ({exc}); using YOLO mask directly.")

        yolo_union = fill_small_holes(keep_significant_components(yolo_union))
        log(f"Auto YOLO seed ready (foreground={100.0 * np.count_nonzero(yolo_union) / yolo_union.size:.1f}%)")
        return yolo_union

    # Last resort: center ellipse heuristic so the pipeline never crashes on unusual clips.
    log("No person detected automatically; falling back to center-prior mask.")
    fallback = np.zeros((h, w), dtype=np.uint8)
    cv2.ellipse(fallback, (w // 2, int(h * 0.52)), (int(w * 0.34), int(h * 0.42)), 0, 0, 360, 255, -1)
    return fallback


@torch.inference_mode()
def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--max-size", type=int, default=720, help="Short side processing size (even)")
    parser.add_argument("--points-json", type=str, default="", help="Optional normalized SAM points JSON")
    parser.add_argument("--device", type=str, default="auto", help="auto | mps | cuda | cpu")
    parser.add_argument("--models-dir", type=str, default=str(Path.home() / ".pocketcraft" / "models"))
    parser.add_argument("--n-warmup", type=int, default=10)
    args = parser.parse_args()

    device = pick_device(args.device)
    models_dir = Path(os.path.expanduser(args.models_dir))
    log(f"Starting worker (device={device}, max_size={args.max_size}, models={models_dir})")

    from matanyone import InferenceCore
    from matanyone.utils.inference_utils import gen_dilate, gen_erosion

    processor = None
    proc_w = 0
    proc_h = 0
    frame_idx = 0

    while True:
        header = read_exact(RAW_STDIN, 8)
        if header is None:
            break
        w, h = struct.unpack(">ii", header)
        raw = read_exact(RAW_STDIN, w * h * 3)
        if raw is None:
            break

        rgb = np.frombuffer(raw, dtype=np.uint8).reshape((h, w, 3)).copy()

        # Lazy-initialize MatAnyone + Frame-0 seed mask on the first received frame.
        if processor is None:
            min_side = min(h, w)
            if args.max_size > 0 and min_side > args.max_size:
                proc_h = int(round(h / min_side * args.max_size / 2.0)) * 2
                proc_w = int(round(w / min_side * args.max_size / 2.0)) * 2
            else:
                proc_h, proc_w = h, w

            seed_mask = build_seed_mask(rgb, args.points_json, models_dir)
            seed_mask = gen_dilate(seed_mask, 6, 6)
            seed_mask = gen_erosion(seed_mask, 6, 6)
            mask_t = torch.from_numpy(seed_mask).float().to(device)
            if mask_t.shape != (proc_h, proc_w):
                mask_t = F.interpolate(
                    mask_t.unsqueeze(0).unsqueeze(0), size=(proc_h, proc_w), mode="nearest"
                )[0, 0]

            log(f"Loading MatAnyone model ({w}x{h} -> processing {proc_w}x{proc_h})...")
            processor = InferenceCore("PeiqingYang/MatAnyone", device=device)

            first_rgb = cv2.resize(rgb, (proc_w, proc_h), interpolation=cv2.INTER_AREA) if (proc_w != w or proc_h != h) else rgb
            first_t = torch.from_numpy(first_rgb).permute(2, 0, 1).float().div_(255.0).to(device)

            processor.step(first_t, mask_t, objects=[1])
            processor.step(first_t, first_frame_pred=True)
            for _ in range(max(0, args.n_warmup - 1)):
                processor.step(first_t, first_frame_pred=True)

            prob = processor.step(first_t)
        else:
            work_rgb = cv2.resize(rgb, (proc_w, proc_h), interpolation=cv2.INTER_AREA) if (proc_w != w or proc_h != h) else rgb
            frame_t = torch.from_numpy(work_rgb).permute(2, 0, 1).float().div_(255.0).to(device)
            prob = processor.step(frame_t)

        pha = processor.output_prob_to_mask(prob)
        pha_u8 = (pha.clamp(0.0, 1.0) * 255.0).byte().cpu().numpy()
        if pha_u8.shape != (h, w):
            pha_u8 = cv2.resize(pha_u8, (w, h), interpolation=cv2.INTER_LINEAR)

        RAW_STDOUT.write(pha_u8.tobytes())
        RAW_STDOUT.flush()
        frame_idx += 1
        if frame_idx == 1 or frame_idx % 50 == 0:
            log(f"Processed {frame_idx} frame(s)")


if __name__ == "__main__":
    main()
