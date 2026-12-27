import os
import re
import subprocess
import time

FFMPEG = ("ffmpeg", "-nostdin", "-v", "error")
MP3_VBR = ("-c:a", "libmp3lame", "-q:a", "0")


def media_environment():
    # urllib consults NO_PROXY even when yt-dlp has an explicit HTTP proxy.
    return {key: value for key, value in os.environ.items() if not key.lower().endswith("_proxy")}


def verified_audio(source, codec, duration_ms, deadline, limit):
    # Decode to count actual samples. A truncated file can still advertise the full duration.
    output = source.with_suffix(".mp3")
    args = ("-f", "mp3") if codec == "mp3" else ("-format_whitelist", "aac,mov,flac")
    if codec == "mp3":
        target = ("-f", "null", "-")
    else:
        bitrate = next(rate for rate in (320, 256, 224, 192, 160) if rate * (duration_ms + 100) // 8 < limit)
        target = ("-c:a", "libmp3lame", "-b:a", f"{bitrate}k", "-fs", str(limit), str(output))
    result = subprocess.run(
        [*FFMPEG, "-xerror", "-protocol_whitelist", "file", *args, "-i", str(source),
         "-map", "0:a:0", "-af", "asetpts=N/SR/TB", "-progress", "pipe:1", *target],
        capture_output=True, timeout=min(15, deadline - time.monotonic()),
    )
    times = re.findall(rb"^out_time_us=(\d+)$", result.stdout, re.MULTILINE)
    if result.returncode or not times or abs(int(times[-1]) - duration_ms * 1000) > 500000:
        return None
    return source if codec == "mp3" else output


def encode(source, root, execute):
    """Write a tagged MP3, preserving a previously verified MP3 stream."""
    audio = root / "track.mp3"
    metadata = source.metadata
    image = source.image
    encoding = ("-c:a", "copy") if source.verified_mp3 else MP3_VBR
    cover_input = ()
    cover_map = ()
    if image:
        cover = root / "cover.jpg"
        cover.write_bytes(image)
        cover_input = ("-i", str(cover))
        cover_map = ("-map", "1:v:0", "-c:v", "copy", "-disposition:v:0", "attached_pic")
    execute(
        *FFMPEG, "-protocol_whitelist", "file,pipe",
        "-i", str(source.path), *cover_input, "-map", "0:a:0", *cover_map,
        "-map_metadata", "-1", *encoding,
        "-id3v2_version", "3", "-metadata", f"title={metadata.title}",
        "-metadata", f"album={metadata.album}", "-metadata", f"artist={', '.join(metadata.track_artists) or metadata.artist}",
        "-metadata", f"album_artist={metadata.artist}",
        "-metadata", f"date={metadata.year}", "-metadata", f"track={metadata.number}", str(audio),
    )
    return audio
