"""Build SCuM-V26's register database from the files generated with the chip.

    python chip/build_regs.py

Reads chip/generated/ (ScumConfig's .dts, .memmap.json and one .regmap.json per block: what was
elaborated, with offsets and widths) and chip/src/ (the Chisel of the four SCuM blocks, whose
regmap.json fields are unnamed). Joins them, checks the two agree field by field (it must print
0 mismatches), and writes chip/scumv26_regs.json (read by host/chipregs.py) and
chip/REGISTERS_V26.md.

Field positions in the JSON are word-based, as the host reaches the chip: TSI moves whole
aligned 32-bit words. `word` is the word holding a field's lowest bit, `lsb` its bit there; a
field wider than what is left of the word continues into the next ones.
"""
import glob
import json
import os
import re

HERE = os.path.dirname(os.path.abspath(__file__))
GEN = os.path.join(HERE, "generated")
SRC = os.path.join(HERE, "src")
CUSTOM = {  # base address -> (key, title, Chisel file)
    0x5000: ("rtc", "RTC timer", "rtc-timer/src/main/scala/RTCTimer.scala"),
    0x8000: ("baseband", "Baseband modem", "baseband/src/main/scala/baseband/BasebandModem.scala"),
    0xA000: ("tuning", "Oscillator / supply tuning", "scumvtuning/src/main/scala/SCUMVTuning.scala"),
    0xD000: ("nfc", "NFC modem", "nfc-modem/src/main/scala/NFCModem.scala"),
}
# Chipyard / rocket-chip standard blocks: key, title, and names for the fields regmap.json leaves
# unnamed (from the blocks' Chisel: TileClockGater / TileResetSetter regmap one rwReg per tile).
STANDARD = {
    0x1000: ("boot", "Boot address", None),
    0x100000: ("clockgate", "Tile clock gater", {(0, 0): ("tile0_clock_en", "RW", "clock enable for the core tile", 1)}),
    0x110000: ("tilereset", "Tile reset setter", {(0, 0): ("tile0_reset", "RW", "holds the core tile in reset", None)}),
    0x2000000: ("clint", "CLINT (timer, software interrupt)", None),
    0xC000000: ("plic", "PLIC (interrupt controller)", None),
    0x10010000: ("gpio", "GPIO", None),
    0x10020000: ("uart", "UART", None),
}
# Writing these starts something in the chip, so the UI writes them only from a button. The RTC's
# TASKS_* are not here: they are levels (registers the RTC clock domain reads continuously), so
# they are ordinary write-only fields.
ACTIONS = {("baseband", "inst"), ("baseband", "lutCmd"), ("baseband", "firCmd"), ("uart", "data")}
NOTES = [
    "RTC (`0x5000`): TASKS_START, TASKS_CLEAR and TASKS_TRIGOVRFLW are **levels**, not pulses: the "
    "counter runs while TASKS_START is 1 and is held at 0 while TASKS_CLEAR is 1, so write 0 back. "
    "Each reaches the RTC through a 32-deep async queue drained at the RTC clock, so a change takes "
    "effect ~32 RTC clocks after the write. The RTC clock is on-chip, not a pin: the 32 MHz analog "
    "clock / 32, ~1 MHz (Intra-Chip I/O sheet), so ~32 us. "
    "The counter block is **never reset** (V26 RTL: its reset synchroniser is reset by the signal it "
    "synchronises), so COUNTER and the prescale divider power up random and the first tick can take up "
    "to 4096 RTC clocks (~4 ms): write TASKS_CLEAR 1 then 0 before use. COUNTER crosses to the bus clock "
    "without synchronisation, so a read during a tick can be torn: read it twice. Found by "
    "`fpga/sim/run.ps1 -Chip`.",
    "Core: one Rocket, `rv64imac` + Zicsr/Zifencei (device-tree ISA string), fast mul/div, no VM. "
    "**No floating point**: `WithFP16` is in the config but there is no FPU, so it adds nothing.",
    "All buses at 350 MHz; CLINT timebase 350 kHz.",
    "Caches: I$ and D$ are **2 KiB each** (32 sets x 1 way x 64 B), not the 8 KiB in the design decks.",
    "Memory: 64 KiB scratchpad at `0x8000_0000`; boot ROM at `0x1_0000`; no off-chip memory port.",
    "AFE and sensor-ADC blocks are commented out of `ScumConfig`: they are not on the chip.",
    "Off-chip access is the serial TileLink port: testchipip `SerialTL` with "
    "`DecoupledInternalSyncSerialPhyParams(phitWidth = 1, flitWidth = 16, freqMHz = 350)`, client only "
    "(the host masters the chip's bus; the chip has no manager behind it). The chip drives TL_CLK.",
    "The host reaches the chip through TSI, in whole aligned 32-bit words. The tuning (`0xA000`) and NFC "
    "(`0xD000`) registers sit at consecutive **byte** addresses, so four of them share a word: a field "
    "write is a read-modify-write of its word (host/chipregs.py does this).",
    "boot-address-reg (`0x1000`) is testchipip's 64-bit boot address; clock-gater (`0x10_0000`) is the "
    "tile's clock enable and tile-reset-setter (`0x11_0000`) its reset (Chipyard standard blocks).",
    "The NFC modem also contains a TSI-to-TileLink master (`TSIToTileLink`), so NFC can reach the bus.",
]


def strip_comments(text):
    return re.sub(r"//[^\n]*", "", text)


def scala_fields(path):
    """{(byteOffset, bitOffset): (width, name, access, desc)} from the last regmap call."""
    text = strip_comments(open(path, encoding="utf-8").read())
    body = text[text.rfind("tlRegmap("):]
    out = {}
    heads = list(re.finditer(r"(0x[0-9A-Fa-f]+)\s*->\s*Seq\(", body))
    for i, m in enumerate(heads):
        chunk = body[m.end():heads[i + 1].start() if i + 1 < len(heads) else len(body)]
        byte = int(m.group(1), 16)
        bit = 0
        for f in re.finditer(r"RegField(\.r|\.w)?\(\s*([\w.]+)\s*,\s*([\w.]+(?:\([^)]*\))?)"
                             r"(?:\s*,\s*RegFieldDesc\(\"(\w+)\"\s*,\s*\"([^\"]*)\")?", chunk):
            acc = {".r": "R", ".w": "W", None: "RW"}[f.group(1)]
            width = int(f.group(2)) if f.group(2).isdigit() else None
            var = f.group(3).split(".")[-1]
            out[(byte, bit)] = (width, f.group(4) or var, acc, f.group(5) or "", var)
            bit += width or 0
    return out, text[:text.rfind("tlRegmap(")]


def scala_resets(text):
    """{variable: reset value} from `val x = RegInit(...)` (first declaration of each name)."""
    out = {}
    for name, init in re.findall(r"val\s+(\w+)\s*=\s*RegInit\(\s*([^\n]*?)\)\s*(?:\n|$)", text):
        if name in out:
            continue
        init = init.strip()
        if init.startswith("false.B"):
            out[name] = 0
        elif init.startswith("true.B"):
            out[name] = 1
        elif m := re.match(r"\"b([01_]+)\"\.U", init):
            out[name] = int(m.group(1).replace("_", ""), 2)
        elif m := re.match(r"\"h([0-9a-fA-F_]+)\"\.U", init):
            out[name] = int(m.group(1).replace("_", ""), 16)
        elif m := re.match(r"(\d+)\.U", init):
            out[name] = int(m.group(1))
        # anything else (an expression of parameters) stays unknown
    return out


def gen_fields(path):
    d = json.load(open(path))["peripheral"]
    res = []
    for rf in d["regfields"]:
        (name, v), = rf.items()
        res.append(dict(byte=int(v["byteOffset"], 16), bit=v["bitOffset"], width=v["bitWidth"],
                        name=name, access=v.get("accessType", ""), desc=v.get("description", ""),
                        group=v.get("group", ""), reset=v.get("resetValue"),
                        read_action=bool(v.get("readAction"))))
    return d["displayName"], int(d["baseAddress"], 16), res


def main():
    dts = open(glob.glob(os.path.join(GEN, "*.dts"))[0]).read()
    dts_names = {int(a, 16): n for n, a in re.findall(r"\b([\w-]+)@([0-9a-f]+) \{", dts)}
    mm = json.load(open(glob.glob(os.path.join(GEN, "*.memmap.json"))[0]))["mapping"]
    sizes = {e["base"][0]: e["size"][0] for e in mm}
    problems = []
    blocks = []
    paths = sorted(glob.glob(os.path.join(GEN, "*.regmap.json")),
                   key=lambda p: int(re.search(r"\.(0x[0-9a-f]+)\.0\.regmap", p).group(1), 16))
    for path in paths:
        disp, base, fields = gen_fields(path)
        src, resets, srcfile = {}, {}, None
        if base in CUSTOM:
            key, title, srcfile = CUSTOM[base]
            src, pre = scala_fields(os.path.join(SRC, srcfile))
            resets = scala_resets(pre)
            names = None
        else:
            key, title, names = STANDARD[base]
        regs = {}
        seen = set()
        for f in fields:
            name, acc, desc, reset = f["name"], f["access"], f["desc"], f["reset"]
            if src:
                s = src.get((f["byte"], f["bit"]))
                if s is None:
                    problems.append("0x%X+0x%X bit %d: in regmap.json, not in source" % (base, f["byte"], f["bit"]))
                else:
                    sw, sname, sacc, sdesc, var = s
                    if sw is not None and sw != f["width"]:
                        problems.append("0x%X+0x%X %s: width source %d vs generated %d" % (base, f["byte"], sname, sw, f["width"]))
                    name, acc, desc = sname, acc or sacc, desc or sdesc
                    reset = resets.get(var) if reset is None else reset
                    seen.add((f["byte"], f["bit"]))
            elif names and (f["byte"], f["bit"]) in names:
                name, acc, desc, reset = names[(f["byte"], f["bit"])]
            elif key == "boot":
                lo = 8 * f["byte"] + f["bit"]
                name, acc = "boot_addr_%d_%d" % (lo + f["width"] - 1, lo), "RW"
                desc = ("boot address bits %d:%d (testchipip BootAddrReg; the core jumps here after a "
                        "TSI boot)" % (lo + f["width"] - 1, lo))
            if name == "reserved":
                continue
            addr = base + f["byte"]
            reg = regs.setdefault(addr, dict(offset=f["byte"], address=addr, fields=[], group=f["group"]))
            reg["fields"].append(dict(
                name=name, access=acc or "RW", description=desc, reset=reset,
                word=(addr * 8 + f["bit"]) // 32 * 4, lsb=(addr * 8 + f["bit"]) % 32, width=f["width"],
                reg_lsb=f["bit"], action=(key, name) in ACTIONS,
                read_side_effect=f["read_action"] or f["group"] == "rxdata"))
        for k, s in sorted(src.items()):
            if k not in seen:
                problems.append("0x%X+0x%X %s: in source, not in regmap.json" % (base, k[0], s[1]))
        reglist = []
        for addr in sorted(regs):
            r = regs[addr]
            fs = r["fields"]
            if len(fs) == 1:
                rname = fs[0]["name"]
            elif r["group"]:
                rname = r["group"]
            elif key == "boot":
                rname = "boot_addr"
            else:
                rname = "%s_%02X" % (key, r["offset"])
            reglist.append(dict(name=rname, address=addr, offset=r["offset"], fields=fs))
        # the boot address is one 64-bit register whose bytes regmap.json lists one by one
        blocks.append(dict(key=key, title=title, generated=disp, dts=dts_names.get(base, ""),
                           base=base, size=sizes.get(base, 0x1000), source=srcfile, registers=reglist))
    db = dict(chip="SCuM-V26", config="ScumConfig", notes=NOTES,
              address_map=[dict(base=e["base"][0], size=e["size"][0], name=e["names"][0]) for e in
                           sorted(mm, key=lambda e: e["base"][0])],
              blocks=blocks)
    with open(os.path.join(HERE, "scumv26_regs.json"), "w", encoding="utf-8") as fh:
        json.dump(db, fh, indent=1)
        fh.write("\n")
    write_md(db)
    nr = sum(len(b["registers"]) for b in blocks)
    nf = sum(len(r["fields"]) for b in blocks for r in b["registers"])
    print("%d blocks, %d registers, %d fields" % (len(blocks), nr, nf))
    print("%d mismatches" % len(problems))
    for p in problems:
        print("  ", p)
    return 1 if problems else 0


def write_md(db):
    md = ["# SCuM-V26 register map", "",
          "Generated by `chip/build_regs.py` from `ScumConfig` (`digital/vlsi/generated-src`, elaborated "
          "2026-10-05; the VCS sim copy is byte-identical) in Felicity Matthews' scumv26 checkout on BWRC, "
          "with names and reset values from the Chisel `regmap(...)` and `RegInit(...)`. Every field's offset "
          "and width was checked against the generated `regmap.json`. Do not edit by hand.", "", "## Notes", ""]
    md += ["- " + n for n in db["notes"]] + [""]
    md += ["## Address map", "", "| Base | Size | Block |", "|---|---|---|"]
    md += ["| `0x%08X` | 0x%X | %s |" % (e["base"], e["size"], e["name"]) for e in db["address_map"]]
    md.append("")
    for b in db["blocks"]:
        md += ["## %s — `0x%X` (`%s`)" % (b["title"], b["base"], b["key"]), ""]
        if b["source"]:
            md += ["Names from `digital/generators/%s`." % b["source"], ""]
        md += ["| Address | Bits | Register | Field | Access | Reset | Description |", "|---|---|---|---|---|---|---|"]
        for r in b["registers"]:
            for f in r["fields"]:
                lo = f["reg_lsb"]
                bits = "%d" % lo if f["width"] == 1 else "%d:%d" % (lo + f["width"] - 1, lo)
                reset = "" if f["reset"] is None else hex(f["reset"])
                desc = (f["description"] or "").replace("|", "/")
                if f["action"]:
                    desc = ("action. " + desc).strip()
                md.append("| `0x%08X` | %s | %s | %s | %s | %s | %s |" % (
                    r["address"], bits, r["name"], f["name"], f["access"], reset, desc))
        md.append("")
    with open(os.path.join(HERE, "REGISTERS_V26.md"), "w", encoding="utf-8") as fh:
        fh.write("\n".join(md) + "\n")


if __name__ == "__main__":
    raise SystemExit(main())
