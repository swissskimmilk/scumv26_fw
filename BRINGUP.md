# Board bring-up log

## Boards

Each board's FT2232H EEPROM carries its own serial, so the PC tells them apart over USB: D2XX
lists `<serial>A` (Vivado's JTAG) and `<serial>B` (the register link; `Board("<serial>B")`),
`ident` prints it, and Vivado's hardware target is `.../Xilinx/<serial>A`. Write the serial on
the board itself too.

| Board | USB serial | Flash image | Last self-test |
|---|---|---|---|
| 1 | SCUM26001 | 562559a (SerialRAM TileLink), flashed 2026-12-03 | 0 failures, 2026-12-03 |
| 2 | SCUM26002 | 562559a (SerialRAM TileLink), flashed 2026-12-03 | 0 failures, 2026-12-03 |

A new board: `program_ftdi -write -ftdi FT2232H -serial SCUM2600<n> -vendor SCuM -board
SCuMV26_FPGA -desc SCuMV26_FPGA -location <from -list>` (spaces, not `=`), then set channel B to
245 FIFO (EEPROM word 0, see Board 1), replug, and write the flash.

## Board 1 — 2026-12-02

JLC assembly only: the DigiKey parts are not fitted (ADC3910 U24, trimmer C52, SMAs, slide
switches SW1–SW3, all pin headers), so no jumpers can be set. Socket empty.

The slide switches are only a manual override to "board" in parallel with the TS3A24159 rail
switches (U2/U3, `sw ... board|dut`), so the 1 V rails still reach the socket through U2/U3 and
R6/R7/R8. The INA237 bus inputs sense the DUT side (VDDD_DUT etc.).

### Programming (all over USB, no external cable)

- FT2232H enumerated blank (0403:6010, no serial).
- `program_ftdi -write -ftdi FT2232H -serial SCUM26001 -vendor SCuM -board SCuMV26_FPGA
  -desc SCuMV26_FPGA -location 0x251` (Vivado 2026.1). Note: the `-name=value` form printed
  nothing and wrote nothing; use spaces.
- Channel B set to 245 FIFO, D2XX (EEPROM word 0 0x0801 -> 0x0101, checksum rewritten, every
  other word unchanged). Needs a replug to take effect. JTAG still found the FPGA afterwards.
- JTAG: XC7A100T, IDCODE 0x13631093. `scum_top.bit` (built Nov 14) loaded to RAM: DONE high.
  XADC die temperature 35.1 °C.
- Config flash: Vivado part `is25lp128f-spi-x1_x2_x4`, JEDEC ID 9D 60 18. `scum_top.bin`
  erased, programmed, verified; boot from flash gives DONE high. Boots from flash on power-up.
- PROGRAM_B (S4) clears the FPGA and reloads from flash (LED1 stops if the flash is empty).

### Host link (channel B)

- ID OK: "SCuMV26 gateware 0.5.0", blocks ADC, I2C, TL, UART.
- 2000 single reads, 0 bad, ~2 ms each (USB round trip).
- Burst reads: 8192 and 65536 words, all correct, 3.75 / 4.91 MB/s.
- frame_errors was 38272 at first read (junk before the link came up); 0 during all traffic
  after zeroing.

### I2C (telemetry bus)

Scan: 0x10 (TLA2528), 0x40 0x41 0x43 0x44 0x45 0x4C (INA237 ×6), 0x47 (DAC broadcast), 0x48
(DAC53401). All expected parts present.

### Supplies

Power-good with DUT rails off: sys_1v8, sys_3v3, fpga_1v8 = 1.

| Rail | Set | INA237 | TLA2528 | Multimeter | Where measured |
|---|---|---|---|---|---|
| VIO | 1.800 V | 1.8000 V, 0.43 mA (no DUT) | 1.8007 V (AIN4) | 1.801 V | socket A4 |
| VBAT, DAC off | 1.384 V | 1.3875 V | | 1.386 V | socket A5 |
| VBAT, DAC 1.20 V | 1.200 V | 1.2031 V | | | |
| VBAT, DAC 1.50 V | 1.500 V | 1.5031 V | | | |
| VBAT, DAC 1.12 / 1.30 / 1.40 / 1.60 V | | 1.1250 / 1.3031 / 1.4031 / 1.6031 V | | | |
| VBAT, `trim 1.25` | 1.250 V closed loop | 1.2500 V (DAC 738) | | | |
| VBAT, `trim 1.55` | 1.550 V closed loop | 1.5500 V (DAC 117) | | 1.549 V | socket A5 |
| VBAT, DAC 1023 (floor) | 1.1097 V | 1.1125 V | | | |
| VBAT, `trim 1.12` | 1.120 V closed loop | 1.1188–1.1219 V (DAC 1007) | | 1.120 V | socket A5 |
| VBAT_RF | follows VBAT | 1.1219 V | | 1.12 V (VBAT at 1.12) | socket B10 |
| VDDD, sw board | 0.865 V | 0.8656 V, 0.081 mA | | 0.866 V | socket K6 |
| VDDA, sw board | 1.015 V | 1.0156 V, 0.071 mA | | 1.015 V | socket H6 |
| RF_VDD, sw board | 1.015 V | 1.0188 V | | 1.015 V | socket D10 |

VBAT DAC range 1.110–1.604 V. Open loop reads a constant +3 mV on the INA237 (one LSB) at
every point; the meter agrees with the INA237 to 1–2 mV, so the offset is the regulator/divider
tolerance and `trim` (closed loop) removes it.

Power-good high on all five DUT regulators. With `sw ... dut` the VDDD/VDDA/RF INA237s read 0 V
(the pin left to the DUT). The VDDD/VDDA currents with an empty socket are their feedback
dividers (0.865 V / 11.2 k, 1.015 V / 14.6 k), so the shunts sit between the regulator and
the divider. TLA2528 SPARE_1–4 float (0.9 V, then 3.2 V once the rails are up).

### DUT I/O

- UART loopback (socket A6 FPGA TX wired to B5 FPGA RX): "hello scum 0123456789" back intact
  at 115200; 9600 and 1 Mbaud OK; 10 × 200 random characters at 1 Mbaud, 0 mismatches.
- DUT reset button S1: `button_resets` counted 1 press.
- Clock counter through the LMK1D (U21): generator (High-Z) into socket J7 = CLK_DIG_OUT =
  IN0+, threshold IN0- = 1.8 V × 768/3258 = 0.42 V, `clk sel dig`, `freq` (100 ms window):

  | Generator | Swing | Reads |
  |---|---|---|
  | 1 MHz | 0–0.85 V | 999,990 Hz |
  | 10 MHz | 0–0.85 V | 9,999,890 Hz (twice, same) |
  | 30 MHz (generator max) | 0–0.85 V | 29,999,650–670 Hz (twice) |
  | 10 MHz | 0.30–0.55 V | 9,999,880–890 Hz |
  | 10 MHz | 0.38–0.47 V | 0 Hz (no edges) |

  A constant -11 ppm (generator vs the board's 100 MHz oscillator). Minimum swing is between
  90 and 250 mV; the DUT clocks are ~0.85–1 V. Input 1 with J10 floating once read a jumpy
  6–7 MHz (a floating input at its threshold chatters), later 0 Hz.
  Input 1: generator 10 MHz 0–0.85 V on socket J10 (CLK_ANA_OUT), `clk sel ana`: 9,999,880–890 Hz;
  `sel dig` then reads 0 Hz, so OSC_IN_SEL switches the LMK1D input correctly.
- NFC demod through U23 (SN74AXC1T45, A side on VDDD 0.866 V): generator 1 Hz 0–0.85 V on socket
  C1, `pin NFC_DEMOD_MCU` sampled every ~0.5 s: 1 0 1 0 ... (12 samples, every one alternating).
  Reads 0 with nothing connected (R94 pull-down on the B side).
- Over-current trip: `trip on` with VIO's limit at 5 mA (draw 0.43 mA): no trip. Limit 0.2 mA:
  TRIPPED within 1 s, every DUT enable and power-good dropped, all rails ~0 V, `ocp_trips` 1,
  board supplies untouched. `ilim vio 0` + `power up` cleared it and every rail came back
  (switches still on board, VBAT DAC setting kept). Left armed, every limit off.
- CORE_RST: `pulse CORE_RST 1000` seen on a scope at socket K4: a 1.8 V -> 0 -> 1.8 V low pulse of
  about 1 ms, clean edges; CORE_RST reads high before and after.
- J16 GPIO (current schematic: pins 1/3/5/2/4/6 = GPIO0–5, 7 = SYS_1V8, 8 = GND; the Nov 4
  netlist in schematica/generated is stale and still shows the old 3-spare header): all six
  driven high read 1.8 V on the meter; as inputs all read 0 (pull-downs), and GPIO3 (pin 2)
  wired to pin 7 read 1 with the other five still 0.
- LMK1D OUT0 (AC coupled through C88/C91 100 nF to the unfitted SMA pads J18 P / J21 N, no
  termination): generator 10 MHz on J7, `clk sel dig`; scope on J18 and J21 shows a 100 ns
  period on the pads (noisy, questionable scope). P/N phase opposition not checked.
- TL_CLK: generator 0–1.8 V on socket F1, `tl`: 1 MHz -> 1000 kHz, 30 MHz -> 30000 kHz (3 reads each).

LED1 = heartbeat (0.5 s), LED2 = host packet (50 ms blink), LED3 = any DUT rail enabled.

## Board 2 — 2026-12-02

Same build (JLC only, socket empty). Everything here was run by the PC alone, with no probe or wire:
the self-test script (scratchpad selftest.py, output selftest_board2.txt).

- FT2232H blank -> `program_ftdi` serial SCUM26002; channel B set to 245 FIFO (word 0 0x0801 ->
  0x0101, checksum 5caf verified first); replugged.
- JTAG: XC7A100T IDCODE 0x13631093. Flash 9D 60 18 erased, programmed, verified; boots from flash,
  DONE high. Die 31.1 °C.
- Link: 2000 reads 0 bad; bursts 3.77 / 4.67 MB/s, all correct; no framing errors during tests.
- I2C: same nine addresses as board 1.
- Rails (INA237): VIO 1.7969 V (board 1: 1.8031; both inside the TPS7A90's ±1 %), VBAT 1.3875,
  VBAT_RF 1.3875, VDDD 0.8656, VDDA 1.0156, RF_VDD 1.0156 V. VIO 0.428 mA, TLA2528 AIN4 1.7974 V.
  All five DUT PGs high.
- Switches: from cold in `dut` the socket side reads 0 V (RF ~0.06–0.13 V: D10 then sees G9's own
  caps); `board` gives the rail. After board -> dut the socket side holds its charge and leaks
  away over ~10 s (VDDD 0.83 -> 0.08 V) since the empty socket draws nothing: not a stuck switch.
- VBAT DAC: open loop 1.12–1.60 V all +3 mV (as board 1); `trim` 1.12 -> 1.1219, 1.55 -> 1.5500 V;
  VBAT_RF follows.
- Trip: no trip at 5 mA; at 0.2 mA TRIPPED, every DUT rail and PG dropped, board supplies up,
  ocp_trips counted, `power up` restored everything.
- GPIO0–5 drive 1/0 and read it back; inputs read 0. CORE_RST pulse returns high.
- Not tested on board 2 (need a probe, wire or generator): socket voltages by meter, UART
  loopback, clock inputs, TL_CLK, NFC demod, CORE_RST pulse width, J16 by meter, LMK1D OUT0.

### Open

- VIO's 0.43 mA with an empty socket is the board itself: the feedback divider (R25 15k + 12k,
  67 µA) plus R41 and R97 (10k, 180 µA each), which U22 (74AUP2G06, inverting open drain)
  pulls low while both UART lines idle high. So VIO's INA237 reads ~0.43 mA above the DUT, and
  the U22 part moves with UART traffic. Use J26 and an external meter for sleep current.
- App telemetry plot labelled current "mmA" (pyqtgraph adds its own SI prefix to "mA"); fixed
  in host/app/telemetry.py by plotting amps.
- ADC: not fitted.
- Scan chain (deferred): it is not in the digital ChipTop (no scan ports there), so it lives in the
  mixed-signal top level (analog/ChipTopWrapper_ScumV26 in the V26 checkout), presumably able to
  override the tuning bits the core's registers drive (SCAN_SEL). Its bit map still to find.
- `status` "zeroing" only re-bases the counters inside one Board object; the FPGA counters never
  clear, so the app and the CLI each see their own zero (frame_errors stays 38272 from boot).
- `ident()` prints `board ,`: Board does not keep the serial it opened when none was passed.
