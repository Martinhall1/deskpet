from __future__ import annotations

import re

PUNCTUATION = re.compile(r"[\s，。！？、；：,.!?;:'\"“”‘’（）()\[\]【】<>《》…—_~`|-]+")
TAGS = re.compile(r"<\|[^|]+\|>")


def normalize_text(text: str) -> str:
    return PUNCTUATION.sub("", TAGS.sub("", text or "")).lower()


def edit_distance(left: str, right: str) -> int:
    left = normalize_text(left)
    right = normalize_text(right)
    if len(left) < len(right):
        left, right = right, left
    previous = list(range(len(right) + 1))
    for i, a in enumerate(left, 1):
        current = [i]
        for j, b in enumerate(right, 1):
            current.append(min(current[-1] + 1, previous[j] + 1, previous[j - 1] + (a != b)))
        previous = current
    return previous[-1]


def normalized_distance(left: str, right: str) -> float:
    a = normalize_text(left)
    b = normalize_text(right)
    denominator = max(len(a), len(b), 1)
    return round(edit_distance(a, b) / denominator, 6)


def cer(reference: str, hypothesis: str) -> float | None:
    ref = normalize_text(reference)
    if not ref:
        return None
    return round(edit_distance(ref, hypothesis) / len(ref), 6)
