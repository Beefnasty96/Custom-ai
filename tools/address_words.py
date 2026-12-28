"""The same street spelling as AddressBook.key in the app. Change both together."""

import re, unicodedata
import regex

LONG = dict(w.split(":") for w in """st:street ave:avenue av:avenue rd:road dr:drive ln:lane blvd:boulevard ct:court pl:place hwy:highway
pkwy:parkway sq:square ter:terrace cir:circle trl:trail expy:expressway tpke:turnpike rte:route rt:route mt:mount ft:fort n:north s:south e:east
w:west ne:northeast nw:northwest se:southeast sw:southwest cv:cove xing:crossing aly:alley plz:plaza hts:heights trce:trace bnd:bend lndg:landing
cres:crescent rdg:ridge vly:valley fwy:freeway byp:bypass co:county""".split())
ORDER = {w: str(i + 1) for i, w in enumerate("first second third fourth fifth sixth seventh eighth ninth tenth".split())}
MARKS = regex.compile(r"\p{M}+")
SPLIT = regex.compile(r"[^\p{L}\p{N}]+")
NTH = re.compile(r"^0*([0-9]+)(st|nd|rd|th)?$")


def of(text):
    text = unicodedata.normalize("NFD", text.lower().replace("'", "").replace("\u2019", ""))
    words = [w for w in SPLIT.split(MARKS.sub("", text)) if w]
    return ["saint" if w == "st" and i == 0 and len(words) > 1 else LONG.get(w, w) for i, w in enumerate(words)]


def key(text):
    out = []
    for w in of(text):
        m = NTH.match(w)
        # "St" can be short for both, and lists of addresses mix them up, so they count as one word.
        out.append(m[1] if m else "street" if w == "saint" else ORDER.get(w, w))
    return " ".join(out)
