"""SCuM-V26 registers by name (chipregs.py), the `chip` command and the sim's chip model."""
import os
import subprocess
import sys
from pathlib import Path

import pytest

HOST = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(HOST))
os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

from scum import Board, BoardError  # noqa: E402
from sim import SimFpga  # noqa: E402
from chipregs import ChipError, ChipRegs, load_db  # noqa: E402


@pytest.fixture
def board():
    sim = SimFpga()
    b = Board(transport=sim)
    b.sim = sim
    b.cmd("power up")
    b.cmd("tl on")
    return b


def test_database_is_current_and_complete():
    chip = HOST.parent / "chip"
    out = subprocess.run([sys.executable, str(chip / "build_regs.py")], capture_output=True, text=True,
                         check=True).stdout
    assert "0 mismatches" in out and "105 registers, 190 fields" in out
    db = load_db()
    keys = [b["key"] for b in db["blocks"]]
    assert keys == ["boot", "rtc", "baseband", "tuning", "nfc", "clockgate", "tilereset", "clint",
                    "plic", "gpio", "uart"]


def test_sim_chip_starts_at_reset_values(board):
    regs = board.chip
    v = regs.read("tuning")
    assert v["tuning.dig_tune_out.dig_tune_out"] == (0x7F, "read")
    assert v["tuning.bgr_temp_ctrl.bgr_temp_ctrl"] == (21, "read")
    assert v["tuning.bgr_vref_ctrl.bgr_vref_ctrl"] == (15, "read")
    assert v["tuning.adc_tune_out_coarse.adc_tune_out_coarse"] == (64, "read")


def test_field_write_keeps_neighbour_bytes(board):
    regs = board.chip
    regs.set("tuning.dig_tune_out", 0x55)              # byte 2 of the word at 0xA000
    assert board.tl_read(0xA000) == [0x00_55_08_40]   # sel_cpu_clk 0, dig 0x55, fine 8, coarse 64
    regs.set("bgr_vref_ctrl", 3)                       # byte 2 of the word at 0xA004
    v = regs.read("tuning")
    assert v["tuning.bgr_temp_ctrl.bgr_temp_ctrl"][0] == 21
    assert v["tuning.bgr_vref_ctrl.bgr_vref_ctrl"][0] == 3
    assert v["tuning.dig_tune_out.dig_tune_out"][0] == 0x55
    with pytest.raises(ChipError, match="7 bits"):
        regs.set("tuning.dig_tune_out", 0x80)


def test_packed_fields_and_wide_fields(board):
    regs = board.chip
    regs.set("baseband.enable_rx_adc", 1)
    regs.set("baseband.current_dac_vco", 0x2A)
    v = regs.read("baseband")
    assert v["baseband.baseband_2C.enable_rx_adc"][0] == 1
    assert v["baseband.baseband_2C.enable_rx_aabuf"][0] == 0
    assert v["baseband.baseband_28.current_dac_vco"][0] == 0x2A
    assert v["baseband.baseband_28.i_DCO_gain"][0] == 32                # reset value kept
    f = regs.find("baseband.lo_counter")                               # 64 bits: two words
    assert [w for w, *_ in f.parts] == [0x80B0, 0x80B4]
    board.sim.stl.regs[0x80B4][0] = 0x1                                # the chip sets it
    assert regs.read(f)[f.key] == (1 << 32, "read")


def test_write_only_shadow_and_read_only(board):
    regs = board.chip
    v = regs.read("rtc")
    assert v["rtc.PRESCALER.PRESCALER"] == (0, "shadow")                # W: the reset value
    regs.set("rtc.PRESCALER", 0x123)
    assert board.tl_read(0x5014) == [0]                                # the chip reads it as 0
    assert regs.read("rtc.PRESCALER")["rtc.PRESCALER.PRESCALER"] == (0x123, "shadow")
    with pytest.raises(ChipError, match="read-only"):
        regs.set("rtc.COUNTER", 5)
    with pytest.raises(ChipError, match="read-only"):
        regs.set("nfc.crc_pass", 1)
    before = board.sim.stl.accesses
    regs.set("nfc.debug_mux_select", 0x11)                           # shares a word with crc_*
    v = regs.read("nfc")
    assert v["nfc.debug_mux_select.debug_mux_select"][0] == 0x11
    assert v["nfc.nfc_cap_dac_tuning_out.nfc_cap_dac_tuning_out"][0] == 7
    assert board.sim.stl.accesses > before


def test_actions_need_a_deliberate_write(board):
    regs = board.chip
    with pytest.raises(ChipError, match="action=True"):
        regs.set("baseband.inst", 0x1234)
    with pytest.raises(ChipError, match="action=True"):
        regs.set("uart.txdata.data", 0x41)
    # the RTC's TASKS_* are levels the RTC reads continuously, so they are plain fields
    regs.set("rtc.TASKS_START", 1)
    import time
    time.sleep(0.05)
    assert regs.read("rtc.COUNTER")["rtc.COUNTER.COUNTER"][0] > 0


def test_reads_with_side_effects_are_skipped(board):
    regs = board.chip
    words = []
    orig = board.tl_read
    board.tl_read = lambda addr, n=1: (words.append((addr, n)), orig(addr, n))[1]
    v = regs.read("uart")
    assert v["uart.rxdata.data"] == (None, "skipped")
    assert all(not (a <= 0x10020004 < a + 4 * n) for a, n in words)
    v = regs.read("uart.rxdata", force=True)
    assert v["uart.rxdata.data"][1] == "read"


def test_find_names_and_addresses(board):
    regs = board.chip
    assert regs.find("0xA002").name == "dig_tune_out"
    assert regs.find("tuning.dig_tune_out").name == "dig_tune_out"
    assert regs.find("i_DCO_gain").reg.name == "baseband_28"
    with pytest.raises(ChipError, match="ambiguous"):
        regs.find("data")                                              # UART tx and rx
    with pytest.raises(ChipError, match="no register"):
        regs.find("nope")


def test_chip_command(board):
    assert board.cmd("chip ls")[3].startswith("tuning")
    assert any("dig_tune_out" in line for line in board.cmd("chip ls tuning"))
    board.cmd("chip set tuning.dig_tune_out 0x10")
    assert board.cmd("chip rd tuning.dig_tune_out")[0].split() == ["tuning.dig_tune_out.dig_tune_out", "0x10"]
    assert "write-only" in board.cmd("chip rd rtc.PRESCALER")[0]
    assert "add force" in board.cmd("chip rd uart.rxdata")[0]
    with pytest.raises(BoardError, match="action"):
        board.cmd("chip set baseband.inst 1")
    board.cmd("chip fire baseband.inst 1")
    board.cmd("chip set rtc.TASKS_START 1")
    with pytest.raises(BoardError, match="chip: no register"):
        board.cmd("chip rd nope")


def test_chip_registers_tab_reads_and_writes_on_the_simulator():
    pytest.importorskip("PySide6")
    import time

    from PySide6.QtWidgets import QApplication, QCheckBox

    from app import theme
    from app.chip_regs import HexSpin
    from app.link import SIM
    from app.main_window import MainWindow

    app = QApplication.instance() or QApplication([])
    theme.apply(app)
    w = MainWindow(port=SIM)

    def wait(cond, timeout=5.0):
        t0 = time.monotonic()
        while not cond():
            app.processEvents()
            if time.monotonic() - t0 > timeout:
                raise AssertionError("timed out")
            time.sleep(0.01)

    w.toggle_connection()
    wait(lambda: w.link.is_open)
    assert w.tabs.isTabEnabled(w.tabs.indexOf(w.chip))
    done = []
    w.link.cmd("power up", lambda _: w.link.cmd("tl on", done.append))
    wait(lambda: done)
    w.show()
    w.tabs.setCurrentWidget(w.chip)
    wait(lambda: w.chip.link_ok)
    w.chip.search.setText("dig_tune")
    shown = [r for r, it in w.chip.items.items() if not it.isHidden()]
    assert shown == ["tuning.dig_tune_out"]
    w.chip.tree.setCurrentItem(w.chip.items["tuning.dig_tune_out"])
    f, spin = w.chip.rows["tuning.dig_tune_out.dig_tune_out"]
    assert isinstance(spin, HexSpin)
    wait(lambda: spin.value() == 0x7F)                     # its reset value, read from the chip
    spin.setValue(0x2A)                                    # an RW field writes at once
    sim = w.link  # the worker's board is not reachable from here: read back through the link
    got = []
    sim.call(lambda b: b.tl_read(0xA000), got.append)
    wait(lambda: got)
    assert got[0] == [0x00_2A_08_40]                       # only byte 2 of the word changed
    w.chip.tree.setCurrentItem(w.chip.items["rtc.TASKS_START"])
    f, box = w.chip.rows["rtc.TASKS_START.TASKS_START"]
    # a level the RTC reads (write-only, not an action): a Write button, not Fire
    assert isinstance(box, QCheckBox) and w.chip.table.cellWidget(0, 5).text() == "Write"
    w.close()
    wait(lambda: not w.link.is_open)


def test_chip_command_needs_the_link():
    sim = SimFpga()
    b = Board(transport=sim)
    with pytest.raises(BoardError, match="host is off"):
        b.cmd("chip rd tuning.dig_tune_out")
