"""Chip registers tab: every SCuM-V26 register by name, over serial TileLink.

Left, the blocks and their registers (filtered by the search box: names and descriptions).
Right, the selected register's fields: a checkbox for a 1-bit field, a hex box for a wider one.
Read-write fields are written as soon as they change (a read-modify-write of their word, so the
other fields of that word keep their values: host/chipregs.py). Write-only fields cannot be read
back: they show what was last written, or their reset value, and are written with their row's
Write button, as are action fields (RTC tasks, the baseband's command ports, UART transmit),
which start something in the chip and so never write on their own. Reading never touches a
word whose read changes the chip (UART receive data, PLIC claim) unless "Read incl. side
effects" is used.
"""
from PySide6.QtCore import Qt, QTimer
from PySide6.QtGui import QColor
from PySide6.QtWidgets import (QAbstractSpinBox, QCheckBox, QHBoxLayout, QHeaderView, QLabel,
                               QLineEdit, QPushButton, QSpinBox, QSplitter, QTableWidget,
                               QTableWidgetItem, QTreeWidget, QTreeWidgetItem, QVBoxLayout, QWidget)

from chipregs import ChipRegs, Register

from .theme import MUTED
from .widgets import mono_font

AUTO_MS = 1000
FIELD_COLS = ("Field", "Bits", "Access", "Reset", "Value", "", "Description")


class HexSpin(QSpinBox):
    """A spin box for a field of up to 31 bits, shown and typed in hex."""

    def __init__(self, width):
        super().__init__()
        self.setDisplayIntegerBase(16)
        self.setPrefix("0x")
        self.setRange(0, (1 << width) - 1)
        self.setButtonSymbols(QAbstractSpinBox.ButtonSymbols.NoButtons)
        self.setKeyboardTracking(False)  # valueChanged only on Enter / focus out, not per key
        self.setMinimumWidth(90)


class WideHex(QLineEdit):
    """A hex entry for fields wider than a spin box holds (the 64-bit counters)."""

    def __init__(self, width):
        super().__init__()
        self.bits = width
        self.setMinimumWidth(150)
        self.setPlaceholderText("hex")

    def value(self):
        v = int(self.text().strip().removeprefix("0x").replace("_", "") or "0", 16)
        if v >> self.bits:
            raise ValueError("more than %d bits" % self.bits)
        return v

    def setValue(self, v):
        self.setText("0x%X" % v)


class ChipRegsTab(QWidget):
    def __init__(self, link):
        super().__init__()
        self.link = link
        self.layout_regs = ChipRegs(None)  # structure only; the board's own ChipRegs does the I/O
        self.values = {}       # field key -> (value, how) as last read or written
        self.raw = {}          # word -> value as last read
        self.current = None    # the selected Register
        self.rows = {}         # field key -> (field, value widget)
        self._loading = False  # set while widgets are filled from a read: no writes then
        self._reading = False

        lay = QVBoxLayout(self)
        top = QHBoxLayout()
        self.state = QLabel("serial TileLink: ?")
        self.tl_btn = QPushButton("TL on")
        self.tl_btn.setToolTip("Hand the TileLink pins to the FPGA's serial TileLink host")
        self.tl_btn.clicked.connect(lambda: self.link.cmd("tl on", lambda _: self.check_link()))
        self.tl_btn.hide()
        self.search = QLineEdit()
        self.search.setPlaceholderText("Search registers, fields, descriptions, addresses")
        self.search.setClearButtonEnabled(True)
        self.search.textChanged.connect(self.filter)
        top.addWidget(self.state)
        top.addWidget(self.tl_btn)
        top.addStretch(1)
        top.addWidget(self.search, 2)
        lay.addLayout(top)

        split = QSplitter(Qt.Orientation.Horizontal)
        self.tree = QTreeWidget()
        self.tree.setHeaderLabels(["Register", "Address", "Value"])
        self.tree.setUniformRowHeights(True)
        self.tree.currentItemChanged.connect(lambda cur, _: self.select(cur))
        self.items = {}  # register key -> tree item
        for b in self.layout_regs.blocks:
            bi = QTreeWidgetItem([b.title, "0x%08X" % b.base, ""])
            bi.setData(0, Qt.ItemDataRole.UserRole, b)
            bi.setToolTip(0, "%s (%s)%s" % (b.title, b.key, "\nnames from " + b.source if b.source else ""))
            for r in b.registers:
                ri = QTreeWidgetItem([r.name, "0x%08X" % r.address, ""])
                ri.setData(0, Qt.ItemDataRole.UserRole, r)
                ri.setToolTip(0, "\n".join("%s [%s] %s" % (f.name, f.bits, f.access) for f in r.fields))
                ri.setFont(1, mono_font())
                ri.setFont(2, mono_font())
                bi.addChild(ri)
                self.items[r.key] = ri
            self.tree.addTopLevelItem(bi)
        self.tree.header().setSectionResizeMode(0, QHeaderView.ResizeMode.ResizeToContents)
        split.addWidget(self.tree)

        right = QWidget()
        rl = QVBoxLayout(right)
        rl.setContentsMargins(6, 0, 0, 0)
        self.title = QLabel("Select a register")
        self.title.setStyleSheet("font-weight:600")
        self.rawline = QLabel("")
        self.rawline.setFont(mono_font())
        self.rawline.setTextInteractionFlags(Qt.TextInteractionFlag.TextSelectableByMouse)
        btns = QHBoxLayout()
        self.read_btn = QPushButton("Read")
        self.read_btn.clicked.connect(lambda: self.read_current())
        self.block_btn = QPushButton("Read block")
        self.block_btn.clicked.connect(self.read_block)
        self.force_btn = QPushButton("Read incl. side effects")
        self.force_btn.setToolTip("Also read words whose read changes the chip:\n"
                                  "UART receive data (pops a byte), PLIC claim (claims an interrupt)")
        self.force_btn.clicked.connect(lambda: self.read_current(force=True))
        self.auto = QCheckBox("Auto refresh (1 s)")
        self.auto.toggled.connect(lambda on: self.timer.start(AUTO_MS) if on else self.timer.stop())
        for w in (self.read_btn, self.block_btn, self.force_btn, self.auto):
            btns.addWidget(w)
        btns.addStretch(1)
        self.table = QTableWidget(0, len(FIELD_COLS))
        self.table.setHorizontalHeaderLabels(FIELD_COLS)
        self.table.verticalHeader().hide()
        self.table.verticalHeader().setDefaultSectionSize(32)
        self.table.setEditTriggers(QTableWidget.EditTrigger.NoEditTriggers)
        self.table.setSelectionMode(QTableWidget.SelectionMode.NoSelection)
        hh = self.table.horizontalHeader()
        for c in range(len(FIELD_COLS) - 1):
            hh.setSectionResizeMode(c, QHeaderView.ResizeMode.ResizeToContents)
        hh.setStretchLastSection(True)
        self.note = QLabel("")
        self.note.setStyleSheet("color:%s" % MUTED)
        self.note.setWordWrap(True)
        rl.addWidget(self.title)
        rl.addWidget(self.rawline)
        rl.addLayout(btns)
        rl.addWidget(self.table, 1)
        rl.addWidget(self.note)
        split.addWidget(right)
        split.setStretchFactor(1, 1)
        split.setSizes([380, 900])
        lay.addWidget(split, 1)

        self.timer = QTimer(self)
        self.timer.timeout.connect(lambda: self.read_current(quiet=True) if self.isVisible() else None)
        self.link_ok = False
        self._set_io(False)

    # ---- link state ---------------------------------------------------------------------

    def showEvent(self, e):
        super().showEvent(e)
        self.check_link()

    def check_link(self):
        def show(s):
            self.link_ok = s["on"] and s["clk_khz"] > 0
            if not s["on"]:
                self.state.setText("Serial TileLink host is off: the registers cannot be reached.")
            elif not s["clk_khz"]:
                self.state.setText("No TL_CLK: the DUT is not clocking the link (is it powered and running?)")
            else:
                self.state.setText("Serial TileLink up, TL_CLK %d kHz" % s["clk_khz"])
            self.tl_btn.setVisible(not s["on"])
            self._set_io(self.link_ok)

        self.link.call(lambda b: b.tl_status(), show,
                       lambda e: (self.state.setText("Serial TileLink: %s" % e), self._set_io(False)),
                       quiet=True)

    def _set_io(self, on):
        for w in (self.read_btn, self.block_btn, self.force_btn, self.auto, self.table):
            w.setEnabled(on)
        if not on:
            self.auto.setChecked(False)

    # ---- tree ---------------------------------------------------------------------------

    def filter(self, text):
        text = text.strip()
        for i in range(self.tree.topLevelItemCount()):
            bi = self.tree.topLevelItem(i)
            any_shown = False
            for j in range(bi.childCount()):
                ri = bi.child(j)
                r = ri.data(0, Qt.ItemDataRole.UserRole)
                show = not text or r.matches(text)
                ri.setHidden(not show)
                any_shown |= show
            bi.setHidden(not any_shown)
            bi.setExpanded(bool(text) and any_shown)

    def select(self, item):
        if item is None:
            return
        obj = item.data(0, Qt.ItemDataRole.UserRole)
        if not isinstance(obj, Register):
            return
        self.current = obj
        self.build_rows(obj)
        self.show_values()
        if self.link_ok:
            self.read_current(quiet=True)

    # ---- field rows ---------------------------------------------------------------------

    def build_rows(self, r):
        self.title.setText("%s.%s   0x%08X   (%s)" % (r.block.key, r.name, r.address, r.block.title))
        self.table.setRowCount(len(r.fields))
        self.rows = {}
        notes = []
        for i, f in enumerate(r.fields):
            for c, text in ((0, f.name), (1, f.bits), (2, f.access),
                            (3, "" if f.reset is None else "0x%X" % f.reset), (6, f.description or "")):
                it = QTableWidgetItem(text)
                if c in (1, 3):
                    it.setFont(mono_font())
                self.table.setItem(i, c, it)
            if f.width == 1:
                w = QCheckBox()
                w.setStyleSheet("margin-left:8px")
            elif f.width <= 31:
                w = HexSpin(f.width)
            else:
                w = WideHex(f.width)
            if not f.writable:
                w.setEnabled(False)
            self.table.setCellWidget(i, 4, w)
            btn = None
            if f.writable and (f.action or not f.readable):
                btn = QPushButton("Fire" if f.action else "Write")
                btn.setToolTip("Starts something in the chip" if f.action else
                               "Write-only: the chip cannot be read back; this writes the value shown")
                if f.action:
                    btn.setStyleSheet("color:#e0a100")
                btn.clicked.connect(lambda _=False, f=f, w=w: self.write_field(f, w, action=f.action))
                self.table.setCellWidget(i, 5, btn)
            else:
                self.table.setCellWidget(i, 5, None)
                if f.writable:  # read-write: write as soon as it changes
                    if isinstance(w, QCheckBox):
                        w.toggled.connect(lambda _=False, f=f, w=w: self.write_field(f, w))
                    elif isinstance(w, HexSpin):
                        w.valueChanged.connect(lambda _=0, f=f, w=w: self.write_field(f, w))
                    else:
                        w.editingFinished.connect(lambda f=f, w=w: self.write_field(f, w))
            self.rows[f.key] = (f, w)
        if any(not f.readable and f.writable for f in r.fields):
            notes.append("Write-only fields read back as 0 on the chip: the value shown is the last "
                         "one written from here, or the reset value.")
        if any(f.action for f in r.fields):
            notes.append("Fire writes an action field: it starts something in the chip.")
        if any(f.read_side_effect for f in r.fields):
            notes.append("Reading this register changes the chip; it is read only with "
                         "\"Read incl. side effects\".")
        if any(len({w for w, *_ in f.parts}) > 1 or self._shares_word(f) for f in r.fields):
            notes.append("Writes are read-modify-write of whole 32-bit words: the other fields "
                         "(and byte registers) sharing a word keep their values.")
        self.note.setText("  ".join(notes))

    def _shares_word(self, f):
        return any(len(self.layout_regs._fields_in_word.get(w, [])) > 1 for w, *_ in f.parts)

    def show_values(self):
        r = self.current
        if r is None:
            return
        self._loading = True
        try:
            for key, (f, w) in self.rows.items():
                v, how = self.values.get(key, (None, ""))
                tip = {"read": "read from the chip", "shadow": "write-only: last written from here, or the reset value",
                       "skipped": "not read: reading it changes the chip", "": "not read yet"}.get(how, how)
                w.setToolTip(tip)
                item = self.table.item(list(self.rows).index(key), 0)
                item.setForeground(QColor(MUTED) if how in ("shadow", "skipped", "") else self.palette().text().color())
                if v is None:
                    continue
                if isinstance(w, QCheckBox):
                    w.setChecked(bool(v))
                else:
                    w.setValue(v)
            words = r.words
            self.rawline.setText("   ".join("0x%08X = %s" % (w, "0x%08X" % self.raw[w] if w in self.raw else "?")
                                            for w in words))
        finally:
            self._loading = False

    # ---- I/O ----------------------------------------------------------------------------

    def _apply(self, regs, vals):
        self.values.update(vals)
        for r in regs:
            ri = self.items.get(r.key)
            if ri is not None:
                shown = []
                for f in r.fields:
                    v, how = vals.get(f.key, (None, ""))
                    shown.append("?" if v is None else ("0x%X" % v) + ("*" if how == "shadow" else ""))
                ri.setText(2, " ".join(shown))
                ri.setToolTip(2, "* = write-only: last written or reset value" if "*" in " ".join(shown) else "")

    def _read(self, regs, force=False, quiet=False):
        if self._reading or not regs:
            return
        self._reading = True

        def done(vals):
            self._reading = False
            self._apply(regs, vals)
            self._raw_from(regs, vals)
            self.show_values()

        def failed(e):
            self._reading = False
            self.state.setText("Read failed: %s" % e)
            self.auto.setChecked(False)
            self.check_link()

        # The tab's Register objects come from the same database as the board's ChipRegs, so
        # the board reads them directly (they carry only addresses and field layout).
        self.link.call(lambda b: b.chip.read(regs, force=force), done, failed, quiet=quiet)

    def _raw_from(self, regs, vals):
        """Rebuild the raw words shown from the field values just read (no second read)."""
        for r in regs:
            for w in r.words:
                v, known = 0, False
                for f, lsb, n in self.layout_regs._fields_in_word.get(w, []):
                    fv, how = vals.get(f.key, (None, ""))
                    if fv is None or how != "read":
                        continue
                    for ww, l2, n2, shift in f.parts:
                        if ww == w:
                            v |= (fv >> shift & ((1 << n2) - 1)) << l2
                            known = True
                if known:
                    self.raw[w] = v

    def read_current(self, force=False, quiet=False):
        if self.current is not None and self.link_ok:
            self._read([self.current], force=force, quiet=quiet)

    def read_block(self):
        if self.current is not None and self.link_ok:
            self._read(self.current.block.registers)

    def write_field(self, f, w, action=False):
        if self._loading:
            return
        try:
            v = int(w.isChecked()) if isinstance(w, QCheckBox) else int(w.value())
        except ValueError as e:
            self.state.setText("%s: %s" % (f.key, e))
            return
        reg = self.current

        def done(_):
            if not f.readable:
                self.values[f.key] = (v, "shadow")
            self._read([reg], quiet=True)

        def failed(e):
            self.state.setText("Write failed: %s" % e)
            self._read([reg], quiet=True)  # show what the chip really holds

        self.link.call(lambda b: b.chip.set(f.key, v, action=action), done, failed)
