from control_plane import MAX_OUTPUT_LENGTH, truncate_utf16

GRINNING_FACE = "\U0001f600"
UTF16_UNITS_PER_EMOJI = 2


def test_truncate_utf16_counts_surrogate_pairs_as_two_units() -> None:
    text = GRINNING_FACE * MAX_OUTPUT_LENGTH

    cut = truncate_utf16(text, MAX_OUTPUT_LENGTH)

    assert len(cut) == MAX_OUTPUT_LENGTH // UTF16_UNITS_PER_EMOJI
    assert len(cut.encode("utf-16-le")) // 2 == MAX_OUTPUT_LENGTH


def test_truncate_utf16_never_splits_a_surrogate_pair() -> None:
    cut = truncate_utf16("a" + GRINNING_FACE * 3, 4)

    assert cut == "a" + GRINNING_FACE


def test_truncate_utf16_removes_nul() -> None:
    assert truncate_utf16("a\x00b", MAX_OUTPUT_LENGTH) == "ab"


def test_truncate_utf16_replaces_a_lone_surrogate_with_a_question_mark() -> None:
    assert truncate_utf16("a\ud800b" + GRINNING_FACE, MAX_OUTPUT_LENGTH) == (
        "a?b" + GRINNING_FACE
    )


def test_truncate_utf16_leaves_short_text_alone() -> None:
    assert truncate_utf16("hello", MAX_OUTPUT_LENGTH) == "hello"
