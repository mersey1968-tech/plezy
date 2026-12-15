import unittest
import tempfile
from pathlib import Path
from align import Cue, Word, estimate, read_srt

LINES = [
    "the narrow road curves sharply", "a yellow bicycle vanished", "her brother opened windows",
    "please bring another chair", "the silver river sparkles", "our neighbor repaired clocks",
    "a sudden thunderstorm arrived", "his favorite coffee tasted bitter", "the little garden flourished",
    "we crossed wooden bridges", "an empty suitcase remained", "the morning train departed",
    "the distant church rang", "a green umbrella folded", "those winter evenings lingered"
]

def fixture(offset=0., scale=1., edit=False, jitter=0., confidence=1.):
    cues, words = [], []
    for i, line in enumerate(LINES):
        true = 12.+i*12
        wrong = (true-offset)/scale
        if edit and i >= len(LINES)//2:
            wrong += 3
        cues.append(Cue(wrong,wrong+2,line))
        for k, token in enumerate(line.split()):
            start = true + .10 + .26*k + jitter*((i%3)-1)
            words.append(Word(token,start,start+.20,confidence))
    return cues,words

class AlignmentTest(unittest.TestCase):
    def test_already_correct_is_unchanged(self):
        c,w=fixture(jitter=.15)
        f=estimate(c,w)
        self.assertEqual(f.status,"already-aligned")
        self.assertEqual((f.scale,f.offset),(1.,0.))

    def test_offset_both_directions(self):
        for offset in (-2.,2.,-8.,8.):
            c,w=fixture(offset=offset,jitter=.08)
            f=estimate(c,w)
            self.assertEqual(f.status,"corrected")
            self.assertLess(abs(f.offset-offset),.15)
            self.assertLess(abs(f.scale-1),.002)

    def test_progressive_drift(self):
        for scale in (.96,1.04,.997,1.003):
            c,w=fixture(offset=1.3,scale=scale,jitter=.05)
            f=estimate(c,w)
            self.assertEqual(f.status,"corrected")
            self.assertLess(abs(f.map(c[-1].start)-(12+14*12)),.15)
            self.assertLess(abs(f.scale-scale),.002)

    def test_wrong_edition_abstains(self):
        c,w=fixture(edit=True)
        self.assertEqual(estimate(c,w).status,"insufficient-confidence")

    def test_mismatched_dialogue_abstains(self):
        c,w=fixture(offset=2.)
        self.assertEqual(estimate(c,[Word("noise",v.start,v.end) for v in w]).status,"insufficient-confidence")

    def test_repeated_dialogue_abstains(self):
        c,w=fixture(offset=2.)
        c=[Cue(x.start,x.end,LINES[0]) for x in c]
        self.assertEqual(estimate(c,w).status,"insufficient-confidence")

    def test_low_confidence_abstains(self):
        c,w=fixture(offset=2.,confidence=.40)
        self.assertEqual(estimate(c,w).status,"insufficient-confidence")

    def test_one_window_cannot_extrapolate(self):
        c,w=fixture(offset=2.)
        self.assertEqual(estimate(c,w[:25]).status,"insufficient-confidence")

    def test_recognition_errors_on_some_lines(self):
        c,w=fixture(offset=2.,jitter=.10)
        w=[v for v in w if not (v.start<40 or 90<v.start<101)]
        f=estimate(c,w)
        self.assertEqual(f.status,"corrected")
        self.assertLess(abs(f.offset-2),.2)

    def test_outlier_does_not_force_a_large_correction(self):
        c,w=fixture(offset=2.)
        c[6]=Cue(c[6].start+5,c[6].end+5,c[6].text)
        self.assertEqual(estimate(c,w).status,"insufficient-confidence")

    def test_srt_parser(self):
        with tempfile.TemporaryDirectory() as d:
            p=Path(d)/"fixture.srt"
            p.write_text("1\n00:00:01,500 --> 00:00:03,000\nhello world\n\n2\n00:01:04,250 --> 00:01:06,500\nsecond line\n")
            self.assertEqual(read_srt(p),[Cue(1.5,3.,"hello world"),Cue(64.25,66.5,"second line")])
if __name__ == "__main__":
    unittest.main()
