# serialtl: testchipip's SerialRAM, generated with SCuM-V26

These 41 files are **generated, unedited**: the host side of serial TileLink that SCuM-V26's own
RTL simulation talks to (`SerialRAM`, instantiated by Chipyard's `HarnessBinders` for
`ScumConfig`), plus every module it instantiates (`plusarg_reader_TestHarness_UNIQUIFIED.v`, the
TileLink monitors' timeout knob, is the one Verilog black box; under synthesis it is a constant). `rtl/tl_host.sv` wraps it. Because it came out of
the same elaboration as the chip, its wire format matches the chip's serial TileLink port by
construction.

- Source: Felicity Matthews' scumv26 checkout on BWRC,
  `/tools/C/felicity_matthews/scumv26_bringup/digital` (commit `ac62fe307`),
  `vlsi/generated-src/chipyard.harness.TestHarness.ScumConfig/gen-collateral/`, elaborated
  2026-10-05 (the `sims/vcs` copy is identical).
- Collected as the transitive closure of module instantiations from `SerialRAM`.
- Generators: testchipip and rocket-chip (BSD-3-Clause / Apache-2.0, UC Berkeley and SiFive);
  Chisel + firtool output. Simulation-only code (TLMonitor assertions, random initialisation)
  sits inside `ifndef SYNTHESIS`, which Vivado defines during synthesis.

Link parameters (from `ScumConfig`): `SerialTLParams(manager = None, client = Some(...),
phyParams = DecoupledInternalSyncSerialPhyParams(phitWidth = 1, flitWidth = 16, freqMHz = 350))`.
The chip drives the clock; the PC drives SerialRAM's TSI port (`TSIToTileLink`).

To refresh for a new chip build, regenerate the closure from that build's `gen-collateral` and
rerun `sim/run.ps1 -Chip`.
