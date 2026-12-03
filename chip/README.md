# SCuM-V26 register database

`scumv26_regs.json` is every memory-mapped register of the SCuM-V26 chip, with its fields, access
and reset value. `host/chipregs.py`, the app's **Chip registers** tab and the `chip` command read it.
`REGISTERS_V26.md` is the same thing for people.

## Where it comes from

Felicity Matthews' checkout of the course's `scumv26` repository on BWRC
(`/tools/C/felicity_matthews/scumv26_bringup/digital`, commit `ac62fe307`, 2026-11-30):

- `generated/`: what Chipyard wrote when it elaborated `ScumConfig` on 2026-10-05
  (`vlsi/generated-src/chipyard.harness.TestHarness.ScumConfig/`; the VCS sim copy is
  byte-identical). The device tree, the memory map and one `regmap.json` per block, with every
  field's offset and width as built. The four SCuM blocks' fields are unnamed there.
- `src/`: the Chisel of those four blocks (RTC timer, baseband modem, oscillator/supply tuning,
  NFC modem), for the names (`regmap(...)`) and reset values (`RegInit(...)`).

`build_regs.py` joins the two and checks that they agree field by field. The source is newer
than the generated files, so a mismatch would mean the source moved after tapeout. At commit
`ac62fe307` there are none.

Unknown and left blank: the boot address register's reset (testchipip's default, not in the
generated files), `tile0_reset`'s (set by the config's `initResetHarts`),
`i_vgaAtten_idealPeakToPeak`'s (`2^(adcBits-1)`, a parameter), and the baseband's command ports
(`inst`, `additionalData`, `lutCmd`, `firCmd`), which are write-only queues, not registers.

## Rebuilding

    python chip/build_regs.py

It must print `0 mismatches`. To take a newer chip build, copy its `generated-src/<config>/` files
(`*.dts`, `*.memmap.json`, `*.regmap.json`) into `generated/` and the four Scala files into `src/`.
