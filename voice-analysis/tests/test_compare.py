from voice_analysis.text import cer, normalized_distance, normalize_text


def test_text_distance_is_not_human_accuracy():
    assert normalize_text("你好，朵朵！") == "你好朵朵"
    assert normalized_distance("今天天气不错", "今天天气很好") > 0
    assert normalized_distance("相同文本", "相同文本") == 0
    assert cer("你好朵朵", "你好朵朵") == 0
    assert cer("", "任意") is None
