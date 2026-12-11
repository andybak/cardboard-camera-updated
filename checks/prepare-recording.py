import argparse
from decimal import Decimal
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile


SIDECARS = ("modern-poses.tsv", "legacy-poses.tsv", "legacy-camera.properties", "frame-times-ns.tsv")


def prepare(recording, output):
    with tempfile.TemporaryDirectory(prefix="sweep-replay-", dir=output.parent) as temporary:
        scratch = Path(temporary)
        with zipfile.ZipFile(recording) as raw:
            entries = raw.namelist()
            if len(entries) != len(set(entries)):
                raise ValueError("The recording contains duplicate files.")
            sidecars = {name: raw.read(name) for name in SIDECARS}
            times = [int(row) for row in sidecars["frame-times-ns.tsv"].splitlines()]
            modern = sidecars["modern-poses.tsv"].splitlines()
            legacy = sidecars["legacy-poses.tsv"].splitlines()
            if not times or times[0] != 0 or len(times) != len(modern) - 1 or len(times) != len(legacy):
                raise ValueError("The frame times, calibration and poses do not describe the same recording.")
            if any(first >= second for first, second in zip(times, times[1:])):
                raise ValueError("The recording's frame times must increase.")
            jpeg_entries = {name for name in entries if name.startswith("frame-") and name.endswith(".jpg")}
            video = "capture.mp4" in entries
            if video:
                if jpeg_entries:
                    raise ValueError("The recording contains both an AVC stream and JPEG frames.")
                copy_item(raw, "capture.mp4", scratch / "capture.mp4")
            else:
                expected = {f"frame-{index:06d}.jpg" for index in range(1, len(times) + 1)}
                if expected != jpeg_entries:
                    raise ValueError("The number of JPEG frames does not match the recorded poses.")
                for name in sorted(expected):
                    copy_item(raw, name, scratch / name)
            audio = "sound.m4a" in entries
            if audio:
                copy_item(raw, "sound.m4a", scratch / "sound.m4a")

        if video:
            check_video_times(scratch, times)
        else:
            timestamps_ms = [(frame_time + 500_000) // 1_000_000 for frame_time in times]
            if any(first >= second for first, second in zip(timestamps_ms, timestamps_ms[1:])):
                raise ValueError("JPEG frame times must increase by at least one video millisecond.")
            write_timeline(scratch / "frames.ffconcat", timestamps_ms)
            encode_video(scratch, timestamps_ms)
        result = scratch / "replay.zip"
        with zipfile.ZipFile(result, "w", zipfile.ZIP_DEFLATED) as bundle:
            bundle.write(scratch / "capture.mp4", "capture.mp4", compress_type=zipfile.ZIP_STORED)
            if audio:
                bundle.write(scratch / "sound.m4a", "sound.m4a", compress_type=zipfile.ZIP_STORED)
            for name, data in sidecars.items():
                bundle.writestr(name, data)
        result.replace(output)
    print(f"Prepared {len(times)} camera frames for both stitchers in {output}")


def copy_item(archive, name, path):
    with archive.open(name) as source, path.open("xb") as destination:
        shutil.copyfileobj(source, destination)


def write_timeline(path, timestamps_ms):
    with path.open("w", encoding="ascii") as timeline:
        timeline.write("ffconcat version 1.0\n")
        for index, current_ms in enumerate(timestamps_ms):
            if index:
                timeline.write(f"duration {(current_ms - timestamps_ms[index - 1]) / 1000:.3f}\n")
            timeline.write(f"file frame-{index + 1:06d}.jpg\noption framerate 1000\n")


def check_video_times(scratch, times):
    packets = subprocess.check_output(["ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries",
                                       "packet=pts_time", "-of", "default=nw=1:nk=1", "capture.mp4"],
                                      cwd=scratch, text=True).splitlines()
    if len(packets) != len(times) or any(abs(Decimal(packet) * 1_000_000 - timestamp // 1000) > 100
                                         for packet, timestamp in zip(packets, times)):
        raise ValueError("The captured AVC timestamps do not match the recording.")


def encode_video(scratch, timestamps_ms):
    args = ["ffmpeg", "-v", "error", "-f", "concat", "-safe", "0", "-i", "frames.ffconcat", "-map", "0:v:0",
            "-fps_mode", "passthrough", "-enc_time_base", "1:1000", "-video_track_timescale", "1000", "-vf",
             "scale=in_range=full:out_range=limited,format=yuv420p", "-color_range", "tv", "-c:v", "libx264",
             "-profile:v", "baseline", "-crf", "16", "-movflags", "+faststart", "capture.mp4"]
    subprocess.run(args, cwd=scratch, check=True)
    packets = subprocess.check_output(
        ["ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries",
         "packet=pts", "-of", "default=nw=1:nk=1", "capture.mp4"], cwd=scratch, text=True,
    )
    if [int(packet) for packet in packets.splitlines()] != timestamps_ms:
        raise ValueError("The encoded video timestamps do not match the recording.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Prepare a Sweep Camera test recording for both stitchers.")
    parser.add_argument("recording", type=Path)
    parser.add_argument("output", type=Path)
    options = parser.parse_args()
    if options.recording.resolve() == options.output.resolve():
        parser.error("The output must be a different file from the original recording.")
    try:
        prepare(options.recording, options.output)
    except (OSError, ValueError, KeyError, zipfile.BadZipFile, subprocess.CalledProcessError) as error:
        parser.exit(1, f"Could not prepare recording. {error}\n")
