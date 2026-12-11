import base64
import hashlib
import json
import math
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile
from fractions import Fraction

STANDARD = b"http://ns.adobe.com/xap/1.0/\0"
EXTENDED = b"http://ns.adobe.com/xmp/extension/\0"
PHOTO = "{http://ns.google.com/photos/1.0/"
PANO = PHOTO + "panorama/}"
AUDIO = PHOTO + "audio/}Data"
RIGHT = PHOTO + "image/}Data"
IDENTIFIER = "{http://ns.adobe.com/xmp/note/}HasExtendedXMP"
GEOMETRY = (
    "ProjectionType", "CroppedAreaLeftPixels", "CroppedAreaTopPixels", "CroppedAreaImageWidthPixels",
    "CroppedAreaImageHeightPixels", "FullPanoWidthPixels", "FullPanoHeightPixels", "InitialViewHeadingDegrees",
)


def read_xmp(path):
    return split_xmp(photo_bytes(path))


def photo_bytes(path):
    if path.suffix.lower() != ".zip":
        return path.read_bytes()
    with zipfile.ZipFile(path) as result:
        if result.namelist().count("original.vr.jpg") != 1:
            raise ValueError("The reference ZIP must contain one original.vr.jpg.")
        return result.read("original.vr.jpg")


def split_xmp(jpeg):
    assert jpeg[:2] == b"\xff\xd8"
    standard = None
    chunks = {}
    chunk_ids = set()
    lengths = set()
    remaining = bytearray(jpeg[:2])
    pos = 2
    while jpeg[pos] == 0xFF:
        if jpeg[pos + 1] == 0xDA:
            remaining += jpeg[pos:]
            break
        end = pos + 2 + int.from_bytes(jpeg[pos + 2:pos + 4], "big")
        payload = jpeg[pos + 4:end]
        if payload.startswith(STANDARD):
            standard = payload[len(STANDARD):]
        elif payload.startswith(EXTENDED):
            block = payload[len(EXTENDED):]
            chunk_ids.add(block[:32])
            length, offset = struct.unpack_from(">II", block, 32)
            lengths.add(length)
            assert offset not in chunks
            chunks[offset] = block[40:]
        else:
            remaining += jpeg[pos:end]
        pos = end

    assert standard and chunks
    extended = bytearray()
    for offset, data in sorted(chunks.items()):
        assert offset == len(extended)
        extended += data

    def attributes(xml):
        return {key: value for node in ET.fromstring(xml).iter() for key, value in node.attrib.items()}

    meta = attributes(standard)
    digest = hashlib.md5(extended).hexdigest().upper()
    assert chunk_ids == {meta[IDENTIFIER].encode("ascii")}
    assert digest == meta[IDENTIFIER].upper()
    assert lengths == {len(extended)}
    return meta, attributes(extended), bytes(remaining), len(chunks)


def main():
    phase, original, dest, *options = sys.argv[1:]
    if phase == "compare":
        if options not in ([], ["--require-match"]):
            raise SystemExit("Usage: check-output.py compare reference.zip-or-photo modern.vr.jpg [--require-match]")
        matched = compare(Path(original), Path(dest))
        if options and not matched:
            raise SystemExit(1)
        return
    if options:
        raise SystemExit(f"Unexpected arguments for {phase}.")
    if phase == "verify-encoder":
        verify_encoder(Path(original), Path(dest))
        return
    dest = Path(dest)
    geometry, reference, reference_left, _ = read_xmp(Path(original))
    if phase == "extract":
        (dest / "reference.m4a").write_bytes(base64.b64decode(reference[AUDIO], validate=True))
        (dest / "reference-left.jpg").write_bytes(reference_left)
        (dest / "reference-right.jpg").write_bytes(payload(reference, RIGHT))
        fields = ("FullPanoWidthPixels", "CroppedAreaLeftPixels", "CroppedAreaTopPixels",
                  "CroppedAreaImageWidthPixels", "CroppedAreaImageHeightPixels")
        (dest / "reference-crop.tsv").write_text("\t".join(geometry[PANO + field] for field in fields))
        return
    for sound, name in ((True, "synth-with-audio"), (False, "synth-silent")):
        meta, embedded, jpeg, count = read_xmp(dest / (name + ".vr.jpg"))
        assert jpeg == (dest / "left.jpg").read_bytes()
        assert payload(embedded, RIGHT) == (dest / "right.jpg").read_bytes()
        assert PANO + "ProjectionType" not in meta
        assert meta[PANO + "CroppedAreaImageWidthPixels"] == meta[PANO + "FullPanoWidthPixels"]
        assert (AUDIO in embedded) == sound
        assert ((PHOTO + "audio/}Mime") in meta) == sound
        if sound:
            assert payload(embedded, AUDIO) == (dest / "reference.m4a").read_bytes()
            assert count > 1
        print(name + ": left JPEG, right JPEG, extended XMP digest and audio verified")


def compare(original, candidate):
    original_data = photo_bytes(original)
    candidate_data = photo_bytes(candidate)
    original_meta, original_xmp, original_left, _ = split_xmp(original_data)
    candidate_meta, candidate_xmp, candidate_left, _ = split_xmp(candidate_data)
    print(f"File bytes identical: {original_data == candidate_data}")
    geometry_matches = True
    for tag in GEOMETRY:
        default = "equirectangular" if tag == "ProjectionType" else None
        expected = original_meta.get(PANO + tag, default)
        actual = candidate_meta.get(PANO + tag, default)
        if expected != actual:
            print(f"{tag}: {expected} -> {actual}")
            geometry_matches = False
    print(f"Panorama geometry identical: {geometry_matches}")

    eyes_match = True
    for eye, expected, actual in (
        ("left", original_left, candidate_left),
        ("right", payload(original_xmp, RIGHT), payload(candidate_xmp, RIGHT)),
    ):
        if jpeg_tables(expected, 0xDB) != jpeg_tables(actual, 0xDB):
            print(f"{eye}: JPEG quantization tables differ")
        if jpeg_tables(expected, 0xC4) != jpeg_tables(actual, 0xC4):
            print(f"{eye}: JPEG Huffman tables differ")
        expected_size = jpeg_size(expected)
        actual_size = jpeg_size(actual)
        if expected_size != actual_size:
            print(f"{eye}: dimensions differ ({expected_size} -> {actual_size})")
            eyes_match = False
            continue
        pixels = decode_rgb(expected, expected_size)
        rebuilt = decode_rgb(actual, actual_size)
        if pixels == rebuilt:
            print(f"{eye}: decoded RGB pixels identical")
            continue
        eyes_match = False
        squared = 0
        max_delta = 0
        different = 0
        for a, b in zip(pixels, rebuilt):
            difference = abs(a - b)
            if difference:
                different += 1
                squared += difference * difference
                max_delta = max(max_delta, difference)
        print(f"{eye}: RMSE {math.sqrt(squared / len(pixels)):.3f}/255, "
              f"peak {max_delta}/255, {100 * different / len(pixels):.2f}% of RGB samples changed")

    expected_audio = payload(original_xmp, AUDIO)
    actual_audio = payload(candidate_xmp, AUDIO)
    print(f"Audio container: {len(expected_audio)} -> {len(actual_audio)} bytes, identical: {expected_audio == actual_audio}")
    audio_matches = not expected_audio and not actual_audio
    if expected_audio and actual_audio:
        expected_packets = audio_packets(expected_audio)
        actual_packets = audio_packets(actual_audio)
        audio_matches = bool(expected_packets) and expected_packets == actual_packets
        print(f"AAC packet payloads and timing: {len(expected_packets)} -> {len(actual_packets)}, identical: {audio_matches}")
    matched = geometry_matches and eyes_match and audio_matches
    print(f"Geometry, eye pixels and audio match: {matched}")
    return matched


def payload(metadata, field):
    return base64.b64decode(metadata.get(field, ""), validate=True)


def verify_encoder(original, candidate):
    _, reference_xmp, reference_left, _ = read_xmp(original)
    _, candidate_xmp, candidate_left, _ = read_xmp(candidate)
    reference_eyes = (reference_left, payload(reference_xmp, RIGHT))
    candidate_eyes = (candidate_left, payload(candidate_xmp, RIGHT))
    for reference, output in zip(reference_eyes, candidate_eyes):
        reference_header = dict(jpeg_segments(reference))
        output_header = dict(jpeg_segments(output))
        assert output_header[0xE0] == reference_header[0xE0]
        assert output_header[0xC0][5:] == reference_header[0xC0][5:]
        assert jpeg_tables(output, 0xDB).keys() == jpeg_tables(reference, 0xDB).keys()
        assert jpeg_tables(output, 0xC4).keys() == jpeg_tables(reference, 0xC4).keys()
        decode_rgb(output, jpeg_size(output))
    print("Shared encoder verified: JFIF 1.01, baseline 4:2:0 and compression table IDs in both eyes")


def jpeg_segments(image):
    pos = 2
    while pos + 3 < len(image) and image[pos] == 0xFF and image[pos + 1] not in (0xDA, 0xD9):
        marker = image[pos + 1]
        length = int.from_bytes(image[pos + 2:pos + 4], "big")
        end = pos + 2 + length
        if length < 2 or end > len(image):
            raise ValueError("Invalid JPEG segment length")
        yield marker, image[pos + 4:end]
        pos = end


def jpeg_size(image):
    for marker, data in jpeg_segments(image):
        if marker in (0xC0, 0xC1, 0xC2, 0xC3):
            height, width = struct.unpack_from(">HH", data, 1)
            return width, height
    raise ValueError("The JPEG has no supported size marker")


def jpeg_tables(image, kind):
    tables = {}
    for marker, data in jpeg_segments(image):
        if marker != kind:
            continue
        at = 0
        while at < len(data):
            table_id = data[at]
            if marker == 0xDB:
                size = 1 + 64 * (2 if table_id >> 4 else 1)
            else:
                size = 17 + sum(data[at + 1:at + 17])
            tables[table_id] = data[at + 1:at + size]
            at += size
    return tables


def decode_rgb(image, size):
    process = subprocess.run(
        ["ffmpeg", "-v", "error", "-f", "mjpeg", "-i", "pipe:0",
         "-frames:v", "1", "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1"],
        input=image, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True,
    )
    w, h = size
    if len(process.stdout) != w * h * 3:
        raise ValueError("Unexpected decoded RGB buffer size")
    return process.stdout


def audio_packets(audio):
    with tempfile.TemporaryDirectory() as directory:
        path = Path(directory) / "embedded.m4a"
        path.write_bytes(audio)
        process = subprocess.run(
            ["ffprobe", "-v", "error", "-select_streams", "a:0", "-show_packets", "-show_streams",
             "-show_entries", "packet=pts,duration,data_hash:stream=time_base",
             "-show_data_hash", "sha256", "-of", "json", str(path)],
            capture_output=True, text=True, check=True,
        )
    data = json.loads(process.stdout)
    if not data.get("streams"):
        return []
    time_base = Fraction(data["streams"][0]["time_base"])
    return [(packet["data_hash"],
             time_base * int(packet["pts"]) if "pts" in packet else None,
             time_base * int(packet["duration"]) if "duration" in packet else None)
            for packet in data.get("packets", [])]


if __name__ == "__main__":
    main()
