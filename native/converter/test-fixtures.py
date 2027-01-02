"""Exercise converter flags with synthetic silence and test noise; no music. Use the exact host build or system FFmpeg."""
from pathlib import Path
import hashlib
import json
import os
import struct
import subprocess
import sys
import tempfile
import zlib
from concurrent.futures import ThreadPoolExecutor

converter = sys.argv[1] if len(sys.argv) > 1 else "ffmpeg"
TAGS = {"title": "Teste de conversão", "artist": "Artista A; Artista B", "album": "Álbum",
        "album_artist": "Artista A", "genre": "Teste", "date": "2026", "track": "1/2", "disc": "1/1",
        "composer": "Compositor", "lyrics": "Texto sintético", "replaygain_track_gain": "-3.0 dB"}

def run(*args):
    return subprocess.check_output(args, stderr=subprocess.PIPE)

def chunk(kind, data):
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xffffffff)

def fixture(path, cover, rate, noise=False):
    source = f"anoisesrc=r={rate}:a=0.15:c=pink:s=42" if noise else f"anullsrc=r={rate}:cl=stereo"
    args = ["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", source]
    if cover: args += ["-i", str(cover), "-map", "0:a", "-map", "1:v", "-c:v", "copy", "-disposition:v", "attached_pic"]
    args += ["-t", "1", "-ac", "2", "-c:a", "flac"]
    for key, value in TAGS.items(): args += ["-metadata", f"{key}={value}"]
    run(*args, str(path))

def convert(source, dest, bitrate="320k", *, old=False, direct=False):
    output_format = dest.suffix[1:]
    args = [converter, "-nostdin", "-max_alloc", "134217728", "-hide_banner", "-loglevel", "error",
            "-nostats", "-progress", "pipe:1"]
    if not old:
        args += ["-stats_period", "0.15", "-filter_threads", "1"]
    encoding = (["-c:a", "libmp3lame", "-b:a", bitrate, "-compression_level", "0", "-id3v2_version", "4"]
                if output_format == "mp3" else
                ["-c:a", "flac", "-sample_fmt", "s32", "-bits_per_raw_sample", "24",
                 "-compression_level", "8" if old else "3"])
    tail = ["-map", "0:a:0", "-map", "0:v?", "-map_metadata", "0", "-map_metadata:s:a:0", "0:s:a:0",
            "-c:v", "copy", "-disposition:v", "attached_pic"] + encoding + [
                "-threads", "2", "-f", output_format, "-y", str(dest)]
    def convert_input(path):
        report = run(*args, "-threads", "2", "-f", source.suffix[1:], "-i", path, *tail)
        assert b"progress=end" in report and b"out_time_us=" in report, "Expected real encoder progress"
    if direct:
        # Linux analog of the optional Android read-only descriptor path.
        # A provider/platform that denies reopening the fd must use the normal staged path.
        with source.open("rb") as handle:
            try:
                convert_input(f"/proc/{os.getpid()}/fd/{handle.fileno()}")
                return True
            except subprocess.CalledProcessError:
                dest.unlink(missing_ok=True)
    convert_input(str(source))
    return False

def pcm(path):
    return run("ffmpeg", "-v", "error", "-i", str(path), "-map", "0:a:0",
               "-f", "s24le", "-c:a", "pcm_s24le", "-")

def verify(path, fmt, rate, cover):
    doc = json.loads(run("ffprobe", "-v", "error", "-show_streams", "-show_format", "-of", "json", str(path)))
    audio = next(s for s in doc["streams"] if s["codec_type"] == "audio")
    assert audio["codec_name"] == fmt and int(audio["sample_rate"]) == rate and audio["channels"] == 2
    if fmt == "flac": assert int(audio["bits_per_raw_sample"]) == 24
    tags = {k.lower(): v for k, v in doc["format"]["tags"].items()}
    for key, expected in TAGS.items(): assert tags.get(key) == expected, (path.name, key, tags.get(key), expected)
    if cover:
        art = run("ffmpeg", "-v", "error", "-i", str(path), "-map", "0:v:0", "-c:v", "copy", "-f", "image2pipe", "-")
        assert art == cover.read_bytes()
    else:
        assert not any(s["codec_type"] == "video" for s in doc["streams"])

with tempfile.TemporaryDirectory(prefix="wavefold-converter-test-") as d:
    root = Path(d)
    cover = root / "art.png"
    cover.write_bytes(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 16, 16, 8, 2, 0, 0, 0)) +
                      chunk(b"IDAT", zlib.compress((b"\0" + bytes([42, 95, 150]) * 16) * 16)) + chunk(b"IEND", b""))
    direct_count = 0
    for index, rate, art, bitrate in [(1, 48000, cover, "320k"), (2, 22050, None, "160k"),
                                      (3, 44100, cover, "320k")]:
        original = root / f"track-{index}.flac"
        encoded = root / f"track-{index}.mp3"
        roundtrip = root / f"converted-{index}.flac"
        fixture(original, art, rate, noise=index == 3)
        checksum = hashlib.sha256(original.read_bytes()).digest()
        direct_count += convert(original, encoded, bitrate, direct=True)
        verify(encoded, "mp3", rate, art)
        old_mp3 = root / f"legacy-{index}.mp3"
        convert(original, old_mp3, bitrate, old=True)
        assert pcm(encoded) == pcm(old_mp3), "MP3 quality settings must remain unchanged"
        mp3_checksum = hashlib.sha256(encoded.read_bytes()).digest()
        direct_count += convert(encoded, roundtrip, direct=True)
        verify(roundtrip, "flac", rate, art)
        old_flac = root / f"legacy-{index}.flac"
        convert(encoded, old_flac, old=True)
        assert pcm(roundtrip) == pcm(old_flac), "FLAC compression effort must not change decoded samples"
        assert hashlib.sha256(original.read_bytes()).digest() == checksum
        assert hashlib.sha256(encoded.read_bytes()).digest() == mp3_checksum
        assert encoded.exists() and roundtrip.exists()
    def parallel_fixture(index):
        rate = 48000 if index % 2 else 44100
        original = root / f"parallel-{index}.flac"
        converted = root / f"parallel-{index}.mp3"
        fixture(original, cover, rate, noise=index % 2 == 1)
        checksum = hashlib.sha256(original.read_bytes()).digest()
        convert(original, converted, direct=True)
        verify(converted, "mp3", rate, cover)
        assert hashlib.sha256(original.read_bytes()).digest() == checksum
    with ThreadPoolExecutor(max_workers=4) as pool:
        list(pool.map(parallel_fixture, range(4)))
print(f"PASS: MP3/FLAC, 48/44.1/22.05 kHz, unchanged originals, 11 tags, exact cover, "
      f"sample-identical old/new output, 3 synthetic tracks; {direct_count}/6 direct descriptor reads; 4 concurrent independent synthetic conversions")
