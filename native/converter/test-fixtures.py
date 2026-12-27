"""Exercise converter flags using synthetic silence only. Run with an exact host build or system FFmpeg."""
from pathlib import Path
import hashlib
import json
import struct
import subprocess
import sys
import tempfile
import zlib

converter = sys.argv[1] if len(sys.argv) > 1 else "ffmpeg"
TAGS = {"title": "Teste de conversão", "artist": "Artista A; Artista B", "album": "Álbum",
        "album_artist": "Artista A", "genre": "Teste", "date": "2026", "track": "1/2", "disc": "1/1",
        "composer": "Compositor", "lyrics": "Texto sintético", "replaygain_track_gain": "-3.0 dB"}

def run(*args):
    return subprocess.check_output(args, stderr=subprocess.PIPE)

def chunk(kind, data):
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xffffffff)

def fixture(path, cover, rate):
    args = ["ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", f"anullsrc=r={rate}:cl=stereo"]
    if cover: args += ["-i", str(cover), "-map", "0:a", "-map", "1:v", "-c:v", "copy", "-disposition:v", "attached_pic"]
    args += ["-t", "1", "-c:a", "flac"]
    for key, value in TAGS.items(): args += ["-metadata", f"{key}={value}"]
    run(*args, str(path))

def convert(source, dest, bitrate="320k"):
    output_format = dest.suffix[1:]
    args = [converter, "-nostdin", "-max_alloc", "134217728", "-hide_banner", "-loglevel", "error",
            "-nostats", "-progress", "pipe:1", "-threads", "2", "-f", source.suffix[1:], "-i", str(source),
            "-map", "0:a:0", "-map", "0:v?", "-map_metadata", "0", "-map_metadata:s:a:0", "0:s:a:0",
            "-c:v", "copy", "-disposition:v", "attached_pic"]
    args += (["-c:a", "libmp3lame", "-b:a", bitrate, "-compression_level", "0", "-id3v2_version", "4"]
             if output_format == "mp3" else
             ["-c:a", "flac", "-sample_fmt", "s32", "-bits_per_raw_sample", "24", "-compression_level", "8"])
    run(*args, "-threads", "2", "-f", output_format, "-y", str(dest))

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
    for index, rate, art, bitrate in [(1, 48000, cover, "320k"), (2, 22050, None, "160k")]:
        original = root / f"track-{index}.flac"
        encoded = root / f"track-{index}.mp3"
        roundtrip = root / f"converted-{index}.flac"
        fixture(original, art, rate)
        checksum = hashlib.sha256(original.read_bytes()).digest()
        convert(original, encoded, bitrate)
        verify(encoded, "mp3", rate, art)
        convert(encoded, roundtrip)
        verify(roundtrip, "flac", rate, art)
        assert hashlib.sha256(original.read_bytes()).digest() == checksum
        assert encoded.exists() and roundtrip.exists()
print("PASS: MP3/FLAC outputs, 48/22.05 kHz, unchanged originals, 11 tags, exact cover on both directions; 2 synthetic tracks")
