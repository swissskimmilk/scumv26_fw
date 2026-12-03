"""SCuM-V26's registers by name, over the serial TileLink link.

    from scum import Board
    from chipregs import ChipRegs
    regs = ChipRegs(Board())
    regs.read("tuning.dig_tune_out")          # {"tuning.dig_tune_out.dig_tune_out": 127, ...}
    regs.set("tuning.dig_tune_out", 100)       # read-modify-write of the word that holds it

The register database is chip/scumv26_regs.json (chip/build_regs.py makes it from the files
generated with the chip). The host reaches the chip only in whole aligned 32-bit words
(Board.tl_read / tl_write, TSI underneath), so:

- A field write is a read-modify-write of its word: the tuning and NFC registers are one byte
  each, four to a word, and writing one must not change its neighbours.
- Write-only fields read back as 0 on the chip. What was last written to them is kept here
  (`shadow`) and used for their bits when another field in the same word is written; until then
  their reset value (or 0) stands in. A read reports them as "shadow".
- Read-only fields are never written (their bits are written back as read; the chip ignores them).
- Some reads change the chip (the UART's receive data pops its FIFO, the PLIC's claim claims an
  interrupt). Reading a register does not touch those words unless `force`.
- Writing an action field (RTC TASKS_*, the baseband's command ports, UART transmit data) starts
  something in the chip. `set` refuses them unless `action=True`, so only a deliberate button or
  command fires them, and refuses a field whose word also holds an action field.
"""
import json
import sys
from pathlib import Path

# from the repo: ../chip; in the packaged app (PyInstaller): <bundle>/chip, see packaging/SCuMV26.spec
DB_PATH = (Path(getattr(sys, "_MEIPASS", "")) / "chip" if getattr(sys, "frozen", False)
           else Path(__file__).resolve().parent.parent / "chip") / "scumv26_regs.json"
_DB = None


def load_db(path=None):
    global _DB
    if path is not None:
        return json.loads(Path(path).read_text(encoding="utf-8"))
    if _DB is None:
        _DB = json.loads(DB_PATH.read_text(encoding="utf-8"))
    return _DB


def field_words(f):
    """[(word address, bit in the word, bits, shift into the field value)] covering a field."""
    out = []
    word, lsb, left, shift = f["word"], f["lsb"], f["width"], 0
    while left > 0:
        n = min(left, 32 - lsb)
        out.append((word, lsb, n, shift))
        word, lsb, left, shift = word + 4, 0, left - n, shift + n
    return out


class ChipError(RuntimeError):
    pass


class Field:
    def __init__(self, block, reg, d):
        self.block, self.reg = block, reg
        self.name = d["name"]
        self.access = d["access"]          # "R", "W" or "RW"
        self.description = d["description"]
        self.reset = d["reset"]            # None when unknown
        self.width = d["width"]
        self.reg_lsb = d["reg_lsb"]        # bit in the register as the chip's regmap numbers it
        self.action = d["action"]
        self.read_side_effect = d["read_side_effect"]
        self.parts = field_words(d)

    @property
    def key(self):
        return "%s.%s.%s" % (self.block.key, self.reg.name, self.name)

    @property
    def readable(self):
        return "R" in self.access

    @property
    def writable(self):
        return "W" in self.access

    @property
    def bits(self):
        lo = self.reg_lsb
        return "%d" % lo if self.width == 1 else "%d:%d" % (lo + self.width - 1, lo)


class Register:
    def __init__(self, block, d):
        self.block = block
        self.name = d["name"]
        self.address = d["address"]
        self.fields = [Field(block, self, f) for f in d["fields"]]

    @property
    def key(self):
        return "%s.%s" % (self.block.key, self.name)

    @property
    def words(self):
        return sorted({w for f in self.fields for w, *_ in f.parts})

    @property
    def write_only(self):
        return all(not f.readable for f in self.fields)

    @property
    def has_action(self):
        return any(f.action for f in self.fields)

    def matches(self, text):
        t = text.lower()
        return (t in self.name.lower() or t in self.block.key or t in self.block.title.lower()
                or "%x" % self.address in t.replace("0x", "").replace("_", "")
                or any(t in f.name.lower() or t in (f.description or "").lower() for f in self.fields))


class Block:
    def __init__(self, d):
        self.key = d["key"]
        self.title = d["title"]
        self.base = d["base"]
        self.size = d["size"]
        self.source = d["source"]
        self.registers = [Register(self, r) for r in d["registers"]]


class ChipRegs:
    def __init__(self, board, db=None):
        self.board = board
        self.db = db or load_db()
        self.blocks = [Block(b) for b in self.db["blocks"]]
        self.shadow = {}  # word address -> value last written there (its write-only bits matter)
        self._fields_in_word = {}
        for b in self.blocks:
            for r in b.registers:
                for f in r.fields:
                    for w, lsb, n, _ in f.parts:
                        self._fields_in_word.setdefault(w, []).append((f, lsb, n))

    # ---- lookup

    @property
    def registers(self):
        return [r for b in self.blocks for r in b.registers]

    def block(self, key):
        for b in self.blocks:
            if b.key == key:
                return b
        raise ChipError("no block %r (blocks: %s)" % (key, ", ".join(b.key for b in self.blocks)))

    def find(self, ref):
        """A Register or Field from "block.reg[.field]", "reg[.field]", "block.field", a bare
        unique field or register name, or a hex address (the register there)."""
        ref = ref.strip()
        if ref.lower().startswith("0x") or all(c in "0123456789abcdefABCDEF_" for c in ref) and len(ref) >= 4:
            try:
                addr = int(ref, 16)
            except ValueError:
                addr = None
            if addr is not None:
                for r in self.registers:
                    if r.address == addr:
                        return r
                raise ChipError("no register at 0x%X" % addr)
        parts = ref.split(".")
        hits = []
        for r in self.registers:
            names = [r.block.key, r.name]
            if parts == names or parts == [r.name]:
                hits.append(r)
            for f in r.fields:
                if parts in ([r.block.key, r.name, f.name], [r.name, f.name], [r.block.key, f.name], [f.name]):
                    hits.append(f)
        # a register named after its only field matches twice: prefer the field
        uniq = []
        for h in hits:
            if isinstance(h, Register) and len(h.fields) == 1 and h.fields[0] in hits:
                continue
            if h not in uniq:
                uniq.append(h)
        if not uniq:
            raise ChipError("no register or field %r" % ref)
        if len(uniq) > 1:
            raise ChipError("%r is ambiguous: %s" % (ref, ", ".join(h.key for h in uniq)))
        return uniq[0]

    # ---- words

    def word_masks(self, word):
        """(readable, writable, action) bit masks of one word."""
        rd = wr = act = 0
        for f, lsb, n in self._fields_in_word.get(word, []):
            m = ((1 << n) - 1) << lsb
            if f.readable:
                rd |= m
            if f.writable:
                wr |= m
            if f.action:
                act |= m
        return rd, wr, act

    def _side_effect_word(self, word):
        return any(f.read_side_effect for f, _, _ in self._fields_in_word.get(word, []))

    def _reset_word(self, word):
        v = 0
        for f, lsb, n in self._fields_in_word.get(word, []):
            if f.reset is not None:
                for w, l2, n2, shift in f.parts:
                    if w == word:
                        v |= (f.reset >> shift & ((1 << n2) - 1)) << l2
        return v

    def read_words(self, words):
        """{word: value} for the given word addresses, in as few TSI reads as runs allow."""
        words = sorted(set(words))
        out = {}
        i = 0
        while i < len(words):
            j = i
            while j + 1 < len(words) and words[j + 1] == words[j] + 4:
                j += 1
            vals = self.board.tl_read(words[i], j - i + 1)
            out.update(zip(words[i:j + 1], vals))
            i = j + 1
        return out

    # ---- registers and fields

    def read(self, ref_or_regs, force=False):
        """Read registers (a ref, a Register, a Block key, or a list of Registers). Returns
        {field key: (value or None, how)} with how "read", "shadow" (write-only: the last value
        written, or the reset value), or "skipped" (its word has read side effects; force to read)."""
        regs = self._regs(ref_or_regs)
        want = set()
        for r in regs:
            for w in r.words:
                rd, _, _ = self.word_masks(w)
                if rd and (force or not self._side_effect_word(w)):
                    want.add(w)
        got = self.read_words(want) if want else {}
        out = {}
        for r in regs:
            for f in r.fields:
                out[f.key] = self.field_value(f, got)
        return out

    def field_value(self, f, words):
        if not f.readable:
            if all(w in self.shadow for w, *_ in f.parts):
                return self._assemble(f, self.shadow), "shadow"
            return f.reset, "shadow"
        if not all(w in words for w, *_ in f.parts):
            return None, "skipped"
        return self._assemble(f, words), "read"

    @staticmethod
    def _assemble(f, words):
        v = 0
        for w, lsb, n, shift in f.parts:
            v |= (words[w] >> lsb & ((1 << n) - 1)) << shift
        return v

    def set(self, ref, value, action=False):
        """Write one field, leaving every other field of its words as it is."""
        f = ref if isinstance(ref, Field) else self.find(ref)
        if isinstance(f, Register):
            if len(f.fields) != 1:
                raise ChipError("%s has several fields: name one (%s)"
                                % (f.key, ", ".join(x.name for x in f.fields)))
            f = f.fields[0]
        if not f.writable:
            raise ChipError("%s is read-only" % f.key)
        if f.action and not action:
            raise ChipError("%s starts something in the chip: write it with action=True" % f.key)
        value = int(value)
        if value < 0 or value >> f.width:
            raise ChipError("%s is %d bits: 0..0x%X" % (f.key, f.width, (1 << f.width) - 1))
        words = [w for w, *_ in f.parts]
        for w in words:
            _, _, act = self.word_masks(w)
            others = act & ~sum(((1 << n) - 1) << lsb for ww, lsb, n, _ in f.parts if ww == w)
            if others:
                raise ChipError("%s shares its word with an action field: writing it would fire that"
                                % f.key)
        readable = [w for w in words if self.word_masks(w)[0] and not self._side_effect_word(w)]
        cur = self.read_words(readable) if readable else {}
        new = {}
        for w in words:
            rd, wr, _ = self.word_masks(w)
            base = self.shadow.get(w, self._reset_word(w))
            v = (cur.get(w, 0) & rd) | (base & ~rd)   # readable bits as read, the rest from the shadow
            for ww, lsb, n, shift in f.parts:
                if ww == w:
                    m = ((1 << n) - 1) << lsb
                    v = v & ~m | (value >> shift & ((1 << n) - 1)) << lsb
            new[w] = v & 0xFFFFFFFF
        for w in words:
            self.board.tl_write(w, [new[w]])
            self.shadow[w] = new[w]
        return new

    def write_register(self, reg, values, action=False):
        """Write several fields of one register (e.g. a write-only command register) in one go:
        values {field name: value}; fields not given keep their current or shadow value."""
        r = reg if isinstance(reg, Register) else self.find(reg)
        if isinstance(r, Field):
            r = r.reg
        if r.has_action and not action:
            raise ChipError("%s starts something in the chip: write it with action=True" % r.key)
        words = r.words
        readable = [w for w in words if self.word_masks(w)[0] and not self._side_effect_word(w)]
        cur = self.read_words(readable) if readable else {}
        new = {}
        for w in words:
            rd, _, _ = self.word_masks(w)
            new[w] = (cur.get(w, 0) & rd) | (self.shadow.get(w, self._reset_word(w)) & ~rd)
        for f in r.fields:
            if f.name in values:
                if not f.writable:
                    raise ChipError("%s is read-only" % f.key)
                v = int(values[f.name])
                if v < 0 or v >> f.width:
                    raise ChipError("%s is %d bits: 0..0x%X" % (f.key, f.width, (1 << f.width) - 1))
                for w, lsb, n, shift in f.parts:
                    m = ((1 << n) - 1) << lsb
                    new[w] = new[w] & ~m | (v >> shift & ((1 << n) - 1)) << lsb
        for w in words:
            self.board.tl_write(w, [new[w] & 0xFFFFFFFF])
            self.shadow[w] = new[w] & 0xFFFFFFFF
        return new

    def _regs(self, x):
        if isinstance(x, Register):
            return [x]
        if isinstance(x, Field):
            return [x.reg]
        if isinstance(x, Block):
            return x.registers
        if isinstance(x, (list, tuple)):
            return [r for item in x for r in self._regs(item)]
        try:
            return self.block(x).registers
        except ChipError:
            return self._regs(self.find(x))
