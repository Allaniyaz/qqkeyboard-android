#!/usr/bin/env python3
"""
Build seed.db from the MySQL dumps of the "qrtrans" dictionaries.

Expects three files in the input directory:
    qrtrans_words.sql  Karakalpak word list, in both scripts
    qrtrans_qqen.sql   Karakalpak-English dictionary: more words, and phrases using them
    qrtrans_ruqq.sql   Russian-Karakalpak dictionary: its translations are the only running
                       Karakalpak text here, so word and word-pair frequencies come from it

Usage:
    python build_seed_from_qrtrans.py [--input texts] [--output ../app/src/main/assets/seed.db]

Everything is worked out in Cyrillic, the script of the running text, and then transliterated, so
that both scripts end up with the same words and frequencies.
"""

import argparse
import math
import re
import unicodedata
from collections import Counter, defaultdict
from pathlib import Path

from build_seed_db import write_db

LETTERS = 'а-яёғқңөүўҳә'
TOKEN = re.compile(f'[{LETTERS}]+(?:-[{LETTERS}]+)*')
RUSSIAN_ENDING = re.compile('(ть(ся)?|ётся|ние|ский|(?<!а)ный|[втмр]ый|ая|ной)$')
SEGMENT_BREAK = re.compile(rf'[^{LETTERS}\s-]+')

# How often a word that is in none of the word lists has to occur in the text to be taken. These
# are mostly inflected forms; below this, misprints and stray Russian words start to dominate.
MIN_UNLISTED_COUNT = 3
MIN_PAIR_COUNT = 2
MAX_NEXT_WORDS = 10  # as many as the keyboard ever asks for

# The usual misprint in the text has a plain letter in place of the Karakalpak one it resembles,
# as in "калыў" for "қалыў". A word is taken for one if the proper spelling is this many times as
# common: real words that differ in the same way, such as "соны" and "соңы", are closer together.
TO_PLAIN_LETTERS = str.maketrans('әғқңөүўҳ', 'агкноуух')
MISPRINT_RATIO = 5
NOT_MISPRINTS = {'жана', 'пас', 'шок'}

# The keyboard uses endings to restore the special letters in inflected words that are not in the
# dictionary. An ending has to be seen after this many different words.
MIN_ENDING_WORDS = 8
MIN_STEM_LENGTH = 3
MAX_ENDING_LENGTH = 9
MAX_COUNT_PER_WORD = 5  # so that a few very common words do not decide which endings are common
BACK_VOWELS = 'аоуыюяaouı'
FRONT_VOWELS = 'әеиөүэáeióú'
# Turns a stem into the name of an action. Those are in the word list, and it makes Russian words
# ending in "у" look like Karakalpak ones.
NOT_ENDINGS = {'ў'}

CYRILLIC_TO_LATIN = {
    'а': 'a', 'ә': 'á', 'б': 'b', 'в': 'v', 'г': 'g', 'ғ': 'ǵ', 'д': 'd', 'е': 'e', 'ё': 'yo',
    'ж': 'j', 'з': 'z', 'и': 'i', 'й': 'y', 'к': 'k', 'қ': 'q', 'л': 'l', 'м': 'm', 'н': 'n',
    'ң': 'ń', 'о': 'o', 'ө': 'ó', 'п': 'p', 'р': 'r', 'с': 's', 'т': 't', 'у': 'u', 'ү': 'ú',
    'ў': 'w', 'ф': 'f', 'х': 'x', 'ҳ': 'h', 'ц': 'c', 'ч': 'ch', 'ш': 'sh', 'щ': 'sh', 'ъ': '',
    'ы': 'ı', 'ь': '', 'э': 'e', 'ю': 'yu', 'я': 'ya',
}
LATIN_TO_CYRILLIC = {
    latin: cyrillic for cyrillic, latin in CYRILLIC_TO_LATIN.items() if latin and cyrillic not in 'щэ'
}
LATIN_UNIT = re.compile('sh|ch|ya|yo|yu|.')

# Misspelled in the Latin half of the word list; the Cyrillic half has them right.
LATIN_MISPRINTS = {
    'abstract', 'adamlıq', 'aldınǵ', 'antibiotic', 'aspect', 'asphalt', 'assistant', 'awdań-awdań',
    'exspresi', 'exspresten', 'isqısta', 'missal', 'ognemet', 'znashok',
}


def to_latin(word: str) -> str:
    word = re.sub('[ьъ]е', 'йе', word)
    word = re.sub('ьо', 'йо', word)
    return ''.join(CYRILLIC_TO_LATIN.get(c, c) for c in word)


def to_cyrillic(word: str) -> str:
    return ''.join(LATIN_TO_CYRILLIC.get(unit, unit) for unit in LATIN_UNIT.findall(word))


# ---------------------------------------------------------------------------
# Reading the dumps
# ---------------------------------------------------------------------------

SQL_STRING = r"'((?:[^'\\]|\\.|'')*)'"


def unquote(value: str) -> str:
    value = re.sub(r"\\(.)|''", lambda m: {'n': '\n', 'r': '\r', 't': '\t'}.get(m[1], m[1] or "'"), value)
    return unicodedata.normalize('NFC', value)


def read_rows(path: Path, row_pattern: str) -> list[tuple[str, ...]]:
    dump = path.read_text(encoding='utf-8')
    rows = re.findall(rf'^\({row_pattern}\)[,;]$', dump, re.M)
    expected = len(re.findall(r"^\(['\d]", dump, re.M))
    if len(rows) != expected:
        raise SystemExit(f'{path.name}: understood {len(rows)} rows out of {expected}')
    return [tuple(unquote(value) for value in (row if isinstance(row, tuple) else (row,))) for row in rows]


def without_tags(html: str) -> str:
    return re.sub(r'<[^>]+>', '.', html).lower()


# ---------------------------------------------------------------------------
# Word lists
# ---------------------------------------------------------------------------

def listed_words(titles: list[str]) -> set[str]:
    """Single words out of [titles], in Cyrillic."""
    result = set()
    latin = set()
    for title in titles:
        title = title.strip().lower()
        if TOKEN.fullmatch(title):
            result.add(title)
        elif re.fullmatch('[a-záóúǵńı]+(?:-[a-záóúǵńı]+)*', title) and title not in LATIN_MISPRINTS:
            latin.add(title)
    # The halves are nearly the same. Transliterating back is ambiguous for loanwords, so it is
    # only done for the few words that the Cyrillic half lacks.
    for word in result:
        latin.discard(to_latin(word))
        latin.discard(to_latin(re.sub('[ьъ]', '', word)))  # also seen: "obekt" for "obyekt"
    return result | {to_cyrillic(word) for word in latin}


# ---------------------------------------------------------------------------
# Running text
# ---------------------------------------------------------------------------

def count_text(segments: list[list[str]], listed: set[str], russian: set[str]) -> tuple[Counter, Counter]:
    """
    Counts words and pairs of neighbours. Untagged Russian phrases are mixed into the text, so a
    word next to a Russian one is not counted.
    """
    total: Counter = Counter()
    counts: Counter = Counter()
    pairs: Counter = Counter()
    for words in segments:
        total.update(words)
        for i, word in enumerate(words):
            if not any(w in russian for w in words[max(i - 1, 0):i] + words[i + 1:i + 2]):
                counts[word] += 1
        pairs.update(zip(words, words[1:]))

    def is_karakalpak(word: str) -> bool:
        return word in listed or (
            len(word) > 2 and word not in russian and not RUSSIAN_ENDING.search(word)
            and counts[word] >= MIN_UNLISTED_COUNT and counts[word] * 2 >= total[word]
        )

    words = Counter({word: count for word, count in counts.items() if is_karakalpak(word)})
    pairs = Counter({
        pair: count for pair, count in pairs.items()
        if pair[0] in words and pair[1] in words and pair[0] != pair[1] and not russian & set(pair)
    })
    return words, pairs


def find_misprints(counts: Counter, listed: set[str], trusted: set[str], russian: set[str]) -> dict[str, str]:
    """
    Maps misprinted words to their proper spelling. Words in [trusted] are never taken for
    misprints, others in [listed] only if the text hardly uses them.
    """
    spellings_of = defaultdict(list)
    for word in sorted(listed | set(counts)):
        spellings_of[word.translate(TO_PLAIN_LETTERS)].append(word)

    exempt = trusted | russian | NOT_MISPRINTS
    misprints = {}
    for spellings in spellings_of.values():
        for word in spellings:
            count = max(counts[word], 1)
            if word in exempt or (word in listed and count > 1):
                continue
            proper = max(
                (s for s in spellings if s != word and all(
                    right == wrong or right.translate(TO_PLAIN_LETTERS) == wrong
                    for right, wrong in zip(s, word)
                )),
                key=lambda s: counts[s],
                default=None,
            )
            if proper and counts[proper] >= MISPRINT_RATIO * count:
                misprints[word] = proper
    return misprints


def follows_back_vowel(stem: str) -> bool:
    return next((vowel in BACK_VOWELS for vowel in reversed(stem) if vowel in BACK_VOWELS + FRONT_VOWELS), True)


def count_endings(text_counts: Counter, dictionary: set[str]) -> Counter:
    """Counts what follows words of the [dictionary] inside the words of the text."""
    words: Counter = Counter()
    uses: Counter = Counter()
    for word, count in text_counts.items():
        for i in range(max(MIN_STEM_LENGTH, len(word) - MAX_ENDING_LENGTH), len(word)):
            if word[:i] in dictionary and word[i:] not in NOT_ENDINGS:
                key = (word[i:], follows_back_vowel(word[:i]))
                words[key] += 1
                uses[key] += min(count, MAX_COUNT_PER_WORD)
    return Counter({key: uses[key] for key, count in words.items() if count >= MIN_ENDING_WORDS})


def split_segments(text: str) -> list[list[str]]:
    text = re.sub(f'=[{LETTERS}]+', '.', text)  # endings quoted on their own: "=дан, =ден"
    return [TOKEN.findall(segment) for segment in SEGMENT_BREAK.split(text)]


def weight(count: int) -> int:
    """
    The keyboard adds these to twice the number of times the user typed a word. Raw counts run
    into the thousands and would bury the user's own words, so they are put on a log scale.
    """
    return 1 + round(2 * math.log2(1 + count))


def main():
    here = Path(__file__).parent
    parser = argparse.ArgumentParser(description='Build the Karakalpak seed dictionary from the qrtrans dumps')
    parser.add_argument('--input', type=Path, default=here / 'texts')
    parser.add_argument('--output', type=Path, default=here.parent / 'app/src/main/assets/seed.db')
    args = parser.parse_args()

    titles = [row[0] for row in read_rows(args.input / 'qrtrans_words.sql', rf'\d+, {SQL_STRING}, (?:\d+|NULL)')]
    qqen = read_rows(args.input / 'qrtrans_qqen.sql', rf'\d+, {SQL_STRING}, {SQL_STRING}')
    ruqq = read_rows(args.input / 'qrtrans_ruqq.sql', rf'{SQL_STRING}, {SQL_STRING}, \d+')

    trusted = listed_words(titles)
    listed = listed_words(titles + [word for word, _ in qqen if word != 'word'])

    segments = []
    russian_counts: Counter = Counter()
    for _, translation in ruqq:
        # Bold is the Russian being translated, italics are remarks.
        russian_counts.update(TOKEN.findall(without_tags(' '.join(re.findall('<b>(.*?)</b>', translation, re.S)))))
        segments += split_segments(without_tags(re.sub('<([bi])>.*?</\\1>', '.', translation, flags=re.S)))
    for word, translation in qqen:
        # Here bold is the Karakalpak phrase, with "~" for the headword.
        for phrase in re.findall('<b>(.*?)</b>', translation, re.S):
            segments += split_segments(without_tags(phrase.replace('~', word)))

    plain_counts = Counter(word for words in segments for word in words)
    russian = {word for word, count in russian_counts.items() if count > plain_counts[word]}

    misprints = find_misprints(plain_counts, listed, trusted, russian)
    listed -= misprints.keys()
    segments = [[misprints.get(word, word) for word in words] for words in segments]

    words, pairs = count_text(segments, listed, russian)
    print(f'{len(listed)} listed words, {sum(w not in listed for w in words)} more from the text')

    word_weights: Counter = Counter()
    for word in sorted(listed | set(words)):
        for key in ((word, 'cyrillic'), (to_latin(word), 'latin')):
            word_weights[key] = max(word_weights[key], weight(words[word]))

    pair_weights: Counter = Counter()
    taken: Counter = Counter()
    for (word, next_word), count in sorted(pairs.items(), key=lambda item: (-item[1], item[0])):
        if count < MIN_PAIR_COUNT or taken[word] == MAX_NEXT_WORDS:
            continue
        taken[word] += 1
        pair_weights[(word, next_word, 'cyrillic')] = weight(count)
        pair_weights[(to_latin(word), to_latin(next_word), 'latin')] = weight(count)

    ending_weights: Counter = Counter()
    for script, convert in (('cyrillic', str), ('latin', to_latin)):
        text_counts: Counter = Counter()
        for words_in_segment in segments:
            text_counts.update(convert(word) for word in words_in_segment)
        dictionary = {word for word, word_script in word_weights if word_script == script}
        for (ending, after_back), count in sorted(count_endings(text_counts, dictionary).items()):
            ending_weights[(ending, after_back, script)] = weight(count)

    write_db(word_weights, pair_weights, args.output, min_freq=1, min_bigram_freq=1, ending_counts=ending_weights)


if __name__ == '__main__':
    main()
