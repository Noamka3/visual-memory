"""Parts of ffmpeg commands that several steps need."""


def fit_into(max_width: int, max_height: int) -> str:
    """An ffmpeg filter that makes the picture small enough, keeps its proportions and never enlarges it.

    Some videos have points that are not square: "sar" says how much wider than high they are, and is
    taken into account. It is only a claim of the file, so one beyond 10 to 1 is taken for a mistake.
    The size is calculated and applied in a single step. Stretching the picture first and making it
    smaller afterwards would let a file with a false "sar" use more than a gigabyte of memory.
    """
    point_shape = "if(between(sar,0.1,10),sar,1)"
    full_width = f"iw*{point_shape}"
    proportions = f"({full_width}/ih)"
    width = f"max(1,round(min(min({max_width},{full_width}),{max_height}*{proportions})))"
    height = f"max(1,round(min(min({max_height},ih),{max_width}/{proportions})))"
    return f"scale=w='{width}':h='{height}':flags=area:out_range=full,setsar=1"
