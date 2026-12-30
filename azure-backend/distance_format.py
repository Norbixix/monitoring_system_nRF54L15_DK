"""Distance labels shared by local viewers and export tools."""


def centimetres(mm):
    """Round millimetres to whole cm, with ties away from zero."""
    rounded = (abs(mm) + 5) // 10
    return str(-rounded if mm < 0 else rounded)
