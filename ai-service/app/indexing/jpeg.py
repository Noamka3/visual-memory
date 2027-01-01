"""The little that this service has to know about JPEG files."""

START = b"\xff\xd8\xff"
END = b"\xff\xd9"
# A frame header begins with one of these two: for ordinary and for progressive pictures.
FRAME_HEADERS = (0xC0, 0xC2)


def is_complete_jpeg(content: bytes) -> bool:
    return content.startswith(START) and content.endswith(END)


def fits_into(content: bytes, max_width: int, max_height: int) -> bool:
    """A few bytes can claim to be a picture that needs gigabytes of memory when somebody opens it."""
    size = read_jpeg_size(content)
    return size is not None and 0 < size[0] <= max_width and 0 < size[1] <= max_height


def read_jpeg_size(content: bytes) -> tuple[int, int] | None:
    """Width and height, or None if this is not a complete JPEG."""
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
