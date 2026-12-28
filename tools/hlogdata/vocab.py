"""Vocabulary and input parsing for callsign labelling.

The model's CTC output is a sequence of canonical symbols: the 26 Latin
letters, 10 digits and ``/``.  Phonetic alphabets (Russian amateur words, NATO,
spoken digits) are only *input aliases*: the operator may type either ``R2ZIH``
or ``Роман два Зинаида Иван Харитон`` and the labeler stores the canonical
``R 2 Z I H`` tokens.  The acoustic model learns to map every pronunciation to
the canonical token, which is exactly what the final app needs.

This keeps the training target compact and independent of the phonetic word a
given operator happens to use.
"""

from __future__ import annotations

import re

LETTERS = list("ABCDEFGHIJKLMNOPQRSTUVWXYZ")
DIGITS = list("0123456789")
SEPARATORS = ["/"]

BLANK_TOKEN = "<blank>"
UNK_TOKEN = "<unk>"

#: All model output tokens. Index 0 is the CTC blank.
TOKENS = [BLANK_TOKEN] + LETTERS + DIGITS + SEPARATORS

# Amateur-radio callsign shape: 1-2 letter prefix, a digit, 1-4 suffix
# characters (at least one letter) and up to two /P, /M, /QRP, /1 suffixes.
_CALLSIGN_RE = re.compile(
    r"^[A-Z]{1,2}[0-9](?=[A-Z0-9]{1,4}(?:/|$))(?=[A-Z0-9]*[A-Z])"
    r"[A-Z0-9]{1,4}(?:/[A-Z0-9]{1,4}){0,2}$"
)
_WORD_RE = re.compile(r"[A-Za-zА-Яа-яЁё0-9/.\-]+")
_ALLOWED_INPUT_RE = re.compile(r"^[A-Za-zА-Яа-яЁё0-9/\-.,;\s]+$")
_CYRILLIC_RE = re.compile(r"[А-Яа-яЁё]")

#: Roots that are never acceptable in callsigns or public metadata. Matching
#: is done after removing digits, slashes and punctuation, so ``H1UI`` is
#: caught as well as ``HUI``.
_LATIN_PROFANITY = (
    "XYU", "HUY", "HUI", "HUEV", "NAHUI", "NAHUY",
    "EBAL", "EBAN", "EBLAN", "PIZD", "PIDOR", "PEDER",
    "BLYAD", "BLIAD", "GOVNO", "GAVNO", "MUDAK", "DOLBO",
    "ZALUPA", "MANDA", "SUKA", "CHLEN",
    "FUCK", "SHIT", "BITCH", "CUNT", "DICK", "COCK",
    "PUSSY", "WHORE", "SLUT",
)
_CYRILLIC_PROFANITY = (
    "ХУЙ", "ХУЯ", "ХУЕ", "ХУИ", "ПИЗД", "ЕБА", "ЕБЛ", "БЛЯД",
    "ПИДОР", "ПЕДЕР", "ГОВНО", "ГАВНО", "МУДАК", "ДОЛБО",
    "ЗАЛУП", "МАНДА", "СУКА", "ХУЕС",
)

#: Limits for one label submission.
MAX_CALLSIGNS_PER_LABEL = 4
MAX_LABEL_TEXT = 300

# Russian amateur radio phonetic alphabet (Latin letters).
RU_PHONETIC: dict[str, str] = {
    "анна": "A", "алексей": "A", "антон": "A",
    "борис": "B", "богдан": "B",
    "цапля": "C", "цезарь": "C",
    "дмитрий": "D",
    "елена": "E",
    "федор": "F",
    "григорий": "G",
    "харитон": "H",
    "иван": "I",
    "женя": "J", "джон": "J",
    "константин": "K",
    "леонид": "L",
    "михаил": "M", "мария": "M",
    "николай": "N",
    "ольга": "O",
    "павел": "P", "петр": "P",
    "щука": "Q", "квебек": "Q",
    "роман": "R",
    "сергей": "S",
    "тамара": "T",
    "ульяна": "U",
    "василий": "V",
    "виктор": "W", "уильям": "W",
    "ксения": "X", "икс": "X",
    "юрий": "Y", "игрек": "Y",
    "зинаида": "Z", "зоя": "Z",
}

# Russian pronunciations of Latin letter names, for operators who spell by name.
LETTER_NAMES: dict[str, str] = {
    "эй": "A", "би": "B", "си": "C", "ди": "D",
    "эф": "F", "джи": "G", "эйч": "H", "ай": "I",
    "джей": "J", "кей": "K", "эль": "L", "эм": "M",
    "эн": "N", "оу": "O", "пи": "P", "кью": "Q",
    "ар": "R", "эс": "S", "ти": "T", "ю": "U",
    "ви": "V", "экс": "X", "уай": "Y", "зед": "Z", "зэ": "Z",
}

NATO: dict[str, str] = {
    "alfa": "A", "alpha": "A",
    "bravo": "B",
    "charlie": "C",
    "delta": "D",
    "echo": "E",
    "foxtrot": "F",
    "golf": "G",
    "hotel": "H",
    "india": "I",
    "juliett": "J", "juliet": "J",
    "kilo": "K",
    "lima": "L",
    "mike": "M",
    "november": "N",
    "oscar": "O",
    "papa": "P",
    "quebec": "Q",
    "romeo": "R",
    "sierra": "S",
    "tango": "T",
    "uniform": "U",
    "victor": "V",
    "whiskey": "W", "whisky": "W",
    "xray": "X",
    "yankee": "Y",
    "zulu": "Z",
}

DIGITS_RU: dict[str, str] = {
    "ноль": "0", "нуль": "0",
    "один": "1", "единица": "1", "раз": "1",
    "два": "2", "двойка": "2",
    "три": "3", "тройка": "3",
    "четыре": "4", "четверка": "4",
    "пять": "5", "пятерка": "5",
    "шесть": "6", "шестерка": "6",
    "семь": "7", "семерка": "7",
    "восемь": "8", "восьмерка": "8",
    "девять": "9", "девятка": "9",
}

DIGITS_EN: dict[str, str] = {
    "zero": "0", "oh": "0",
    "one": "1",
    "two": "2",
    "three": "3",
    "four": "4",
    "five": "5",
    "six": "6",
    "seven": "7",
    "eight": "8",
    "nine": "9", "niner": "9",
}

#: Words that are not part of a callsign; ignored when parsing a transcript.
SERVICE_WORDS: frozenset[str] = frozenset({
    "cq", "de", "qrz", "qsl", "qth", "qrm", "qsb", "qsy",
    "73", "59", "88",
    "прием", "вас", "слышу", "позывной", "радио", "ответ", "ответьте",
    "перехожу", "на", "с", "и",
})

#: Words that produce a separator or a callsign suffix.
SUFFIX_WORDS: dict[str, str] = {
    "дробь": "/", "слэш": "/", "slash": "/",
    "portable": "/P", "портативный": "/P", "портабл": "/P",
    "mobile": "/M", "мобильный": "/M",
    "qrp": "/QRP",
}


class LabelError(ValueError):
    """Raised when operator input cannot be turned into a callsign."""


def tokenize(callsign: str) -> list[str]:
    """Splits a canonical callsign into model tokens."""
    return list(callsign)


def is_offensive(text: str) -> bool:
    """True when text contains a blocked profane root (Latin or Cyrillic)."""
    raw = str(text or "").upper().replace("Ё", "Е")
    latin = "".join(ch for ch in raw if "A" <= ch <= "Z")
    cyrillic = "".join(ch for ch in raw if "А" <= ch <= "Я")
    return (
        any(root in latin for root in _LATIN_PROFANITY)
        or any(root in cyrillic for root in _CYRILLIC_PROFANITY)
    )


def normalize(text: str) -> str:
    """Accepts a Latin callsign and returns its canonical form."""
    value = text.strip().upper().replace(" ", "").replace("-", "")
    if not value:
        raise LabelError("пустой позывной")
    if _CYRILLIC_RE.search(value):
        raise LabelError(
            "кириллица не поддерживается: наберите латиницей или "
            "фонетическими словами (Роман, два, Зинаида, ...)"
        )
    if not re.fullmatch(r"[A-Z0-9/]+", value):
        raise LabelError("позывной может содержать только A-Z, 0-9 и / (суффикс)")
    if not 3 <= len(value) <= 20:
        raise LabelError("длина позывного должна быть от 3 до 20 символов")
    if not _CALLSIGN_RE.fullmatch(value) or is_offensive(value):
        raise LabelError(
            "позывной должен быть в формате любительского позывного "
            "(например, R2ZIH или UA3ABC/P)"
        )
    return value


def parse_label(text: str) -> tuple[str, list[str]]:
    """Parses operator input into ``(callsign, tokens)``.

    Input may be a Latin callsign (``R2ZIH``) or a phonetic phrase
    (``Роман два Зинаида Иван Харитон``, ``Romeo Two Zulu India Hotel``).
    Service words such as ``CQ`` and ``de`` are ignored.
    """
    if len(text) > MAX_LABEL_TEXT:
        raise LabelError(
            f"слишком длинный ввод (максимум {MAX_LABEL_TEXT} символов)"
        )
    raw = text.strip()
    if not raw:
        raise LabelError("введите позывной")
    if not _ALLOWED_INPUT_RE.fullmatch(raw):
        raise LabelError(
            "недопустимые символы: используйте латиницу, кириллицу "
            "для фонетики, цифры, пробел, запятую и /"
        )

    compact = raw.upper().replace(" ", "")
    if (
        not any(char.isspace() for char in raw)
        and not _CYRILLIC_RE.search(raw)
        and re.fullmatch(r"[A-Z0-9/]+", compact)
    ):
        callsign = normalize(compact)
        return callsign, tokenize(callsign)

    normalized = raw.lower().replace("ё", "е").replace("дабл-ю", "дабл ю")
    words = _WORD_RE.findall(normalized)
    if not words:
        raise LabelError("не понял ввод")

    parts: list[str] = []
    mode: str | None = None
    callsign_chunks = 0
    i = 0
    while i < len(words):
        word = words[i].replace("-", "").replace(".", "")
        if word == "дабл" and i + 1 < len(words) and words[i + 1] in ("ю", "you", "u"):
            parts.append("W")
            i += 2
            continue
        if word in SERVICE_WORDS:
            i += 1
            continue
        if word in SUFFIX_WORDS:
            parts.append(SUFFIX_WORDS[word])
            i += 1
            continue
        mapped = _map_word(word)
        if mapped is None:
            raise LabelError(f"не понял слово «{words[i]}»")

        if _is_latin_chunk(word):
            if mode == "phonetic":
                raise LabelError(
                    "смешанный ввод: укажите либо латиницей, либо фонетикой"
                )
            mode = "latin"
            if any(char.isdigit() for char in word):
                callsign_chunks += 1
                if callsign_chunks > 1:
                    raise LabelError(
                        "два позывных в одной строке: разделите их запятой"
                    )
        else:
            if mode == "latin":
                raise LabelError(
                    "смешанный ввод: укажите либо латиницей, либо фонетикой"
                )
            mode = "phonetic"
        parts.append(mapped)
        i += 1

    callsign = normalize("".join(parts))
    return callsign, tokenize(callsign)


def parse_labels(text: str) -> tuple[list[str], list[str]]:
    """Parses one or more callsigns separated by commas into flat tokens.

    A single over often contains two callsigns ("UA3ABC UA3ABC de R2ZIH").
    The operator types both, in the order heard, separated by a comma; the
    model target is then the concatenation of their tokens.
    """
    if len(text) > MAX_LABEL_TEXT:
        raise LabelError(
            f"слишком длинный ввод (максимум {MAX_LABEL_TEXT} символов)"
        )
    chunks = [chunk for chunk in re.split(r"[,;\n]+", text) if chunk.strip()]
    if not chunks:
        raise LabelError("введите позывной")
    if len(chunks) > MAX_CALLSIGNS_PER_LABEL:
        raise LabelError(
            "слишком много позывных в одной метке "
            f"(максимум {MAX_CALLSIGNS_PER_LABEL})"
        )
    callsigns: list[str] = []
    tokens: list[str] = []
    for chunk in chunks:
        callsign, chunk_tokens = parse_label(chunk)
        callsigns.append(callsign)
        tokens.extend(chunk_tokens)
    return callsigns, tokens


def _is_latin_chunk(word: str) -> bool:
    """True for raw Latin/digit input such as ``r2zih`` or ``/p``.

    Components spelled out as phonetic words (``роман``, ``two``) do not
    match, even though they eventually map to Latin letters.
    """
    if word in RU_PHONETIC or word in NATO or word in DIGITS_RU:
        return False
    if word in DIGITS_EN or word in LETTER_NAMES:
        return False
    return bool(re.fullmatch(r"[a-z0-9/]+", word))


def _map_word(word: str) -> str | None:
    if word in RU_PHONETIC:
        return RU_PHONETIC[word]
    if word in NATO:
        return NATO[word]
    if word in DIGITS_RU:
        return DIGITS_RU[word]
    if word in DIGITS_EN:
        return DIGITS_EN[word]
    if word in LETTER_NAMES:
        return LETTER_NAMES[word]
    # A Latin callsign chunk typed between phonetic words, e.g. "R2ZIH".
    if re.fullmatch(r"[a-z0-9/]+", word):
        return word.upper()
    return None
