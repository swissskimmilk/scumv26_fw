# scumv26: the SCuM-V26 chip RTL, for simulation only

`ChipTop` of SCuM-V26 (`ScumConfig`) and everything it instantiates: the 404 files of
Chipyard's `chipyard.harness.TestHarness.ScumConfig.top.f`, `Analog.v`, `plusarg_reader.v`, and
`...top.mems.v` (the caches' and scratchpad's memory macros as behavioural models, which the VCS
flow adds separately). **Generated, unedited.** `run.ps1 -Chip` simulates the FPGA's gateware
against it (`tb_scum_top.sv` with `CHIP` defined), so the serial TileLink link, the address map
and the registers are checked against the taped-out design.

- Source: Felicity Matthews' scumv26 checkout on BWRC,
  `/tools/C/felicity_matthews/scumv26_bringup/digital` (commit `ac62fe307`),
  `sims/vcs/generated-src/chipyard.harness.TestHarness.ScumConfig/gen-collateral/`
  (byte-identical to the `vlsi/` copy the chip was built from, 2026-10-05).
- The TSMC16 pad cells the `Tstech16*IOCell` wrappers instantiate (`PDDWUWSWCDGS_H/_V`) come from
  the PDK and are not here; `../scumv26_pads.sv` is a behavioural stand-in written from the
  wrappers' port comments.
- Not for synthesis or distribution outside the project.
