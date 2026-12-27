"""The little that this service has to know about JPEG files."""

from pathlib import Path

START = b"\xff\xd8\xff"
END = b"\xff\xd9"
# A frame header begins with one of these two: for ordinary and for progressive pictures.
FRAME_HEADERS = (0xC0, 0xC2)


def is_complete_jpeg(content: bytes) -> bool:
    return content.startswith(START) and content.endswith(END)


def read_jpeg_size(file: Path) -> tuple[int, int] | None:
    """Width and height, or None if the file is not a complete JPEG."""
    content = file.read_bytes()
    if not is_complete_jpeg(content):
        return None

    # After the start come blocks: 0xFF, the kind, and the length of the block in two bytes.
    position = 2
    while position + 9 <= len(content) and content[position] == 0xFF:
        kind = content[position + 1]
        if kind in FRAME_HEADERS:
            height = int.from_bytes(content[position + 5 : position + 7])
            width = int.from_bytes(content[position + 7 : position + 9])
            return width, height
        position += 2 + int.from_bytes(content[position + 2 : position + 4])
    return None
