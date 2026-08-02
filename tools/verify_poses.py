#!/usr/bin/env python3
"""Verify a MineSplat COLMAP export before spending GPU hours on it.

The whole point of this pipeline is that poses are known rather than solved, which means nothing
downstream will complain if a sign convention is wrong -- training just silently produces mush.
This script is the gate: it reprojects the exported point cloud through the exported poses and
shows you where the points land.

Usage:
    python verify_poses.py <session_dir> --stats
    python verify_poses.py <session_dir> --overlay 6
    python verify_poses.py <session_dir> --probe 120 70 -240

<session_dir> is the folder holding images/ and sparse/0/.
"""

from __future__ import annotations

import argparse
import math
import random
import sys
from dataclasses import dataclass
from pathlib import Path

try:
    import numpy as np
except ImportError:
    sys.exit("numpy is required: pip install numpy")


@dataclass
class Camera:
    camera_id: int
    model: str
    width: int
    height: int
    params: list[float]

    @property
    def fx(self) -> float:
        return self.params[0]

    @property
    def fy(self) -> float:
        return self.params[1] if self.model == "PINHOLE" else self.params[0]

    @property
    def cx(self) -> float:
        return self.params[2] if self.model == "PINHOLE" else self.params[1]

    @property
    def cy(self) -> float:
        return self.params[3] if self.model == "PINHOLE" else self.params[2]

    def vertical_fov_deg(self) -> float:
        return math.degrees(2.0 * math.atan(self.height / (2.0 * self.fy)))

    def horizontal_fov_deg(self) -> float:
        return math.degrees(2.0 * math.atan(self.width / (2.0 * self.fx)))


@dataclass
class Image:
    image_id: int
    qvec: np.ndarray  # w, x, y, z
    tvec: np.ndarray
    camera_id: int
    name: str

    def rotation(self) -> np.ndarray:
        w, x, y, z = self.qvec
        return np.array([
            [1 - 2 * (y * y + z * z), 2 * (x * y - w * z), 2 * (x * z + w * y)],
            [2 * (x * y + w * z), 1 - 2 * (x * x + z * z), 2 * (y * z - w * x)],
            [2 * (x * z - w * y), 2 * (y * z + w * x), 1 - 2 * (x * x + y * y)],
        ])

    def centre(self) -> np.ndarray:
        """Camera position in world space: C = -R^T t."""
        return -self.rotation().T @ self.tvec


def _data_lines(path: Path):
    with path.open("r", encoding="utf-8") as handle:
        for raw in handle:
            line = raw.strip()
            if line and not line.startswith("#"):
                yield line


def read_cameras(path: Path) -> dict[int, Camera]:
    cameras: dict[int, Camera] = {}
    for line in _data_lines(path):
        parts = line.split()
        cameras[int(parts[0])] = Camera(
            camera_id=int(parts[0]),
            model=parts[1],
            width=int(parts[2]),
            height=int(parts[3]),
            params=[float(v) for v in parts[4:]],
        )
    return cameras


def read_images(path: Path) -> list[Image]:
    # images.txt stores two lines per record; the second holds 2D observations and is blank here,
    # so filtering out empties and taking every remaining line works.
    images = []
    for line in _data_lines(path):
        parts = line.split()
        if len(parts) < 10:
            continue
        images.append(Image(
            image_id=int(parts[0]),
            qvec=np.array([float(v) for v in parts[1:5]]),
            tvec=np.array([float(v) for v in parts[5:8]]),
            camera_id=int(parts[8]),
            name=parts[9],
        ))
    return images


def read_points(path: Path) -> tuple[np.ndarray, np.ndarray]:
    xyz, rgb = [], []
    for line in _data_lines(path):
        parts = line.split()
        xyz.append([float(v) for v in parts[1:4]])
        rgb.append([int(v) for v in parts[4:7]])
    if not xyz:
        return np.zeros((0, 3)), np.zeros((0, 3), dtype=int)
    return np.array(xyz), np.array(rgb, dtype=int)


def read_pose_log(path: Path) -> dict[str, np.ndarray]:
    """Reads minecraft_poses.csv: image_name -> [x, y, z, yaw, pitch]."""
    if not path.exists():
        return {}
    poses = {}
    with path.open("r", encoding="utf-8") as handle:
        next(handle, None)  # header
        for line in handle:
            line = line.strip()
            if not line:
                continue
            parts = line.split(",")
            poses[parts[0]] = np.array([float(v) for v in parts[1:6]])
    return poses


def mc_world_to_camera(yaw_deg: float, pitch_deg: float) -> np.ndarray:
    """Independent reimplementation of the Minecraft -> COLMAP rotation.

    Deliberately written from the convention rather than ported from the Java, so that agreeing
    with the export is real evidence and not a shared bug.
    """
    yaw = math.radians(yaw_deg)
    pitch = math.radians(pitch_deg)
    cos_pitch = math.cos(pitch)
    forward = np.array([-math.sin(yaw) * cos_pitch, -math.sin(pitch), math.cos(yaw) * cos_pitch])
    right = np.array([-math.cos(yaw), 0.0, -math.sin(yaw)])
    up = np.cross(right, forward)
    return np.stack([right, -up, forward])


def check_against_pose_log(images: list[Image], pose_log: dict[str, np.ndarray]) -> int:
    """The decisive check: does images.txt match the raw Minecraft poses it came from?

    Reprojection statistics alone cannot catch a transposed rotation -- the model stays
    self-consistent and points still land in frame. Comparing against the source poses does.
    """
    print("cross-check against minecraft_poses.csv")
    worst_centre = (0.0, "")
    worst_angle = (0.0, "")
    missing = 0

    for img in images:
        record = pose_log.get(img.name)
        if record is None:
            missing += 1
            continue
        expected_centre = record[:3]
        expected_rotation = mc_world_to_camera(record[3], record[4])

        centre_error = float(np.linalg.norm(img.centre() - expected_centre))

        # Frobenius rather than the usual acos(trace) geodesic. Near zero rotation acos is badly
        # conditioned -- it turns the file's 1e-10 rounding into a reported 1e-3 degrees -- while
        # ||R1 - R2||_F stays linear in the angle and reports the true error.
        frobenius = float(np.linalg.norm(expected_rotation - img.rotation()))
        angle_error = math.degrees(frobenius / math.sqrt(2.0))

        if centre_error > worst_centre[0]:
            worst_centre = (centre_error, img.name)
        if angle_error > worst_angle[0]:
            worst_angle = (angle_error, img.name)

    if missing:
        print(f"  {missing} images have no entry in the pose log")
    print(f"  max camera-centre error : {worst_centre[0]:.3e} blocks  ({worst_centre[1] or 'n/a'})")
    print(f"  max rotation error      : {worst_angle[0]:.3e} degrees ({worst_angle[1] or 'n/a'})")

    if worst_centre[0] > 1e-4 or worst_angle[0] > 1e-4:
        print()
        print("  FAIL: images.txt does not match the poses it was generated from.")
        print("        The extrinsics conversion is wrong. Do not train on this model.")
        return 1
    print("  PASS: extrinsics match the source poses exactly.")
    return 0


def project(image: Image, camera: Camera, points: np.ndarray):
    """Returns (uv, in_front, in_frame) for every point."""
    cam = (image.rotation() @ points.T).T + image.tvec
    in_front = cam[:, 2] > 1e-6
    depth = np.where(in_front, cam[:, 2], 1.0)
    u = camera.fx * cam[:, 0] / depth + camera.cx
    v = camera.fy * cam[:, 1] / depth + camera.cy
    uv = np.stack([u, v], axis=1)
    in_frame = in_front & (u >= 0) & (u < camera.width) & (v >= 0) & (v < camera.height)
    return uv, in_front, in_frame


def cmd_stats(session: Path, cameras, images, xyz, rgb, pose_log) -> int:
    print(f"session      : {session}")
    print(f"images       : {len(images)}")
    print(f"points3D     : {len(xyz)}")
    print()

    for cam in cameras.values():
        print(f"camera {cam.camera_id} : {cam.model} {cam.width}x{cam.height}")
        print(f"  fx,fy      : {cam.fx:.3f}, {cam.fy:.3f}")
        print(f"  cx,cy      : {cam.cx:.3f}, {cam.cy:.3f}")
        print(f"  FOV        : {cam.vertical_fov_deg():.3f} deg vertical, "
              f"{cam.horizontal_fov_deg():.3f} deg horizontal")
        centred = abs(cam.cx - cam.width / 2) < 0.5 and abs(cam.cy - cam.height / 2) < 0.5
        print(f"  principal  : {'centred' if centred else 'OFF-CENTRE - unusual, check this'}")
    print()

    centres = np.array([img.centre() for img in images])
    print("camera centre extent (Minecraft world coords)")
    for axis, label in enumerate("XYZ"):
        print(f"  {label}: {centres[:, axis].min():9.2f} .. {centres[:, axis].max():9.2f}")
    print()

    status = 0
    if pose_log:
        status = check_against_pose_log(images, pose_log)
        print()
    else:
        print("NO minecraft_poses.csv: cannot verify the extrinsics conversion. This file is")
        print("written next to the model by the mod; without it only weak checks are possible.")
        print()
        status = 1

    if len(xyz) == 0:
        print("NO POINTS: 3DGS has nothing to initialise from. Set pointsPerPose > 0 and recapture.")
        return 1

    print("point cloud extent")
    for axis, label in enumerate("XYZ"):
        print(f"  {label}: {xyz[:, axis].min():9.2f} .. {xyz[:, axis].max():9.2f}")
    print()

    # A coarse sanity check only. It is weak on its own: with a wide FOV and a compact scene, even
    # a transposed rotation can still put most points in frame. The pose-log comparison above is
    # what actually decides correctness.
    fractions = []
    for img in images:
        _, _, in_frame = project(img, cameras[img.camera_id], xyz)
        fractions.append(in_frame.mean())
    fractions = np.array(fractions)

    print(f"points landing in frame: mean {fractions.mean() * 100:.1f}%, "
          f"median {np.median(fractions) * 100:.1f}%, max {fractions.max() * 100:.1f}%")
    blind = int((fractions == 0).sum())
    print(f"images seeing no points: {blind} / {len(images)}")
    print()

    if fractions.mean() < 0.01:
        print("FAIL: almost nothing reprojects into frame.")
        return 1
    if blind > len(images) * 0.5:
        print("WARN: over half the images see no points. Expected for a very large sparse")
        print("      district, suspicious for a compact scene.")

    if status == 0:
        print("Model looks correct. Run --overlay and confirm markers sit on real surfaces.")
    return status


def cmd_overlay(session: Path, cameras, images, xyz, rgb, count: int, seed: int) -> int:
    try:
        from PIL import Image as PILImage, ImageDraw
    except ImportError:
        sys.exit("Pillow is required for overlays: pip install pillow")

    if len(xyz) == 0:
        sys.exit("no points to overlay")

    out_dir = session / "verify"
    out_dir.mkdir(exist_ok=True)

    rng = random.Random(seed)
    sample = rng.sample(images, min(count, len(images)))

    written = 0
    for img in sample:
        image_path = session / "images" / img.name
        if not image_path.exists():
            print(f"skip {img.name}: file missing")
            continue

        camera = cameras[img.camera_id]
        uv, _, in_frame = project(img, camera, xyz)

        picture = PILImage.open(image_path).convert("RGB")
        if picture.size != (camera.width, camera.height):
            print(f"WARN {img.name}: image is {picture.size} but camera says "
                  f"{(camera.width, camera.height)} -- intrinsics will not match")
        draw = ImageDraw.Draw(picture)

        visible = np.nonzero(in_frame)[0]
        # Nearest points first so the markers you see are the surfaces closest to the camera,
        # which are the ones whose alignment is easiest to judge by eye.
        cam_space = (img.rotation() @ xyz[visible].T).T + img.tvec
        order = visible[np.argsort(cam_space[:, 2])][:4000]

        for idx in order:
            u, v = uv[idx]
            colour = tuple(int(c) for c in rgb[idx])
            draw.ellipse([u - 2, v - 2, u + 2, v + 2], fill=colour, outline=(255, 0, 255))

        target = out_dir / f"overlay_{img.name}"
        picture.save(target)
        written += 1
        print(f"{target}  ({len(order)} markers)")

    print()
    print(f"wrote {written} overlays to {out_dir}")
    print("Each marker should sit on the surface whose colour it carries. Markers floating in")
    print("the sky, or offset consistently in one direction, mean the poses are wrong.")
    return 0


def cmd_prune(session: Path, images: list[Image]) -> int:
    """Drop frames whose image file is missing or empty.

    A model that lists an image which is not on disk will fail partway through training. The mod
    prunes these itself now, but sessions captured before that fix still need repairing.
    """
    images_dir = session / "images"
    sparse = session / "sparse" / "0"

    doomed = set()
    for img in images:
        path = images_dir / img.name
        if not path.exists() or path.stat().st_size == 0:
            doomed.add(img.name)

    if not doomed:
        print(f"all {len(images)} listed images are present and non-empty; nothing to prune")
        return 0

    print(f"pruning {len(doomed)} frame(s) with missing or empty images:")
    for name in sorted(doomed)[:20]:
        print(f"  {name}")
    if len(doomed) > 20:
        print(f"  ... and {len(doomed) - 20} more")

    # images.txt: two physical lines per record, so records must be rebuilt as pairs.
    images_txt = sparse / "images.txt"
    raw = images_txt.read_text(encoding="utf-8").splitlines()
    kept = []
    for line in raw:
        if line.startswith("#") or not line.strip():
            continue
        parts = line.split()
        if len(parts) >= 10 and parts[9] not in doomed:
            kept.append(line)

    images_txt.replace(images_txt.with_suffix(".txt.bak"))
    with images_txt.open("w", encoding="utf-8") as handle:
        handle.write("# Image list with two lines of data per image:\n")
        handle.write("#   IMAGE_ID, QW, QX, QY, QZ, TX, TY, TZ, CAMERA_ID, NAME\n")
        handle.write("#   POINTS2D[] as (X, Y, POINT3D_ID)\n")
        handle.write(f"# Number of images: {len(kept)}, mean observations per image: 0\n")
        for line in kept:
            handle.write(line + "\n\n")
    print(f"\nimages.txt: {len(raw)} lines -> {len(kept)} records (backup at images.txt.bak)")

    # Keep the pose log in step, since --stats joins the two by image name.
    pose_log = session / "minecraft_poses.csv"
    if pose_log.exists():
        lines = pose_log.read_text(encoding="utf-8").splitlines()
        header, rows = lines[0], lines[1:]
        survivors = [r for r in rows if r.split(",")[0] not in doomed]
        pose_log.replace(pose_log.with_suffix(".csv.bak"))
        pose_log.write_text("\n".join([header] + survivors) + "\n", encoding="utf-8")
        print(f"minecraft_poses.csv: {len(rows)} -> {len(survivors)} rows (backup at .csv.bak)")

    print("\nRe-run with --stats to confirm the model is still consistent.")
    return 0


def cmd_probe(session: Path, cameras, images, point: list[float], limit: int) -> int:
    target = np.array([point])
    print(f"probing world point {point}")
    print()
    hits = 0
    for img in images:
        camera = cameras[img.camera_id]
        uv, in_front, in_frame = project(img, camera, target)
        if not in_frame[0]:
            continue
        hits += 1
        centre = img.centre()
        distance = float(np.linalg.norm(centre - target[0]))
        print(f"  {img.name}: pixel ({uv[0][0]:7.1f}, {uv[0][1]:7.1f})  "
              f"camera at ({centre[0]:.1f}, {centre[1]:.1f}, {centre[2]:.1f})  {distance:.1f} blocks away")
        if hits >= limit:
            print(f"  ... stopping at {limit}")
            break
    if hits == 0:
        print("  visible in no image")
    print()
    print("Open those images and check the pixel really is the block you named.")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("session", type=Path, help="directory holding images/ and sparse/0/")
    parser.add_argument("--stats", action="store_true", help="summarise the model and check reprojection")
    parser.add_argument("--overlay", type=int, metavar="N", help="write N overlay images")
    parser.add_argument("--seed", type=int, default=0, help="sample seed for --overlay")
    parser.add_argument("--probe", nargs=3, type=float, metavar=("X", "Y", "Z"),
                        help="report where a world point lands in each image")
    parser.add_argument("--probe-limit", type=int, default=10)
    parser.add_argument("--prune-missing", action="store_true",
                        help="remove frames whose image file is missing or empty")
    args = parser.parse_args()

    sparse = args.session / "sparse" / "0"
    if not sparse.is_dir():
        sys.exit(f"no COLMAP model at {sparse}")

    cameras = read_cameras(sparse / "cameras.txt")
    images = read_images(sparse / "images.txt")
    xyz, rgb = read_points(sparse / "points3D.txt")
    pose_log = read_pose_log(args.session / "minecraft_poses.csv")

    if not images:
        sys.exit("images.txt has no records")

    if args.prune_missing:
        return cmd_prune(args.session, images)
    if args.probe:
        return cmd_probe(args.session, cameras, images, args.probe, args.probe_limit)
    if args.overlay:
        return cmd_overlay(args.session, cameras, images, xyz, rgb, args.overlay, args.seed)
    return cmd_stats(args.session, cameras, images, xyz, rgb, pose_log)


if __name__ == "__main__":
    raise SystemExit(main())
