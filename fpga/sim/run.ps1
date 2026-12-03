# Simulate scum_top with Vivado's xsim. Run from anywhere:
#   .\fpga\sim\run.ps1         every register block, against behavioural models (tb_scum_top.sv)
#   .\fpga\sim\run.ps1 -Chip   the serial TileLink link against SCuM-V26's own RTL (tb_chip.sv)
# Prints one pass/FAIL line per check and ends with "ALL n CHECKS PASSED".
param([switch]$Chip)
$ErrorActionPreference = "Stop"
$here = $PSScriptRoot
$rtl = Join-Path $here "..\rtl"
$vivado = if ($env:XILINX_VIVADO) { $env:XILINX_VIVADO } else { "C:\AMDDesignTools\2026.1\Vivado" }
if (-not $env:XILINXD_LICENSE_FILE) { $env:XILINXD_LICENSE_FILE = "$env:APPDATA\Xilinx\Xilinx.lic" }
$work = Join-Path $here $(if ($Chip) { "work_chip" } else { "work" })
New-Item -ItemType Directory -Force $work | Out-Null
Push-Location $work
try {
    $src = @("scum_regs_pkg.sv", "sync2.sv", "ft245_async.sv", "host_bridge.sv", "sys_ctrl.sv",
             "power_ctrl.sv", "clk_counter.sv", "dut_io.sv", "gpio.sv", "i2c_master.sv", "adc.sv",
             "async_fifo.sv", "tl_host.sv", "uart.sv", "scum_top.sv") | ForEach-Object { Join-Path $rtl $_ }
    $src += Get-ChildItem (Join-Path $rtl "serialtl\*") -Include *.sv, *.v | ForEach-Object { $_.FullName }
    if ($Chip) {
        $tb = "tb_chip"
        $src += Get-ChildItem (Join-Path $here "scumv26\*") -Include *.sv, *.v | ForEach-Object { $_.FullName }
        $src += Join-Path $here "scumv26_pads.sv"
    } else {
        $tb = "tb_scum_top"
    }
    # a file list: the chip alone is 400 files, past what one command line holds
    $src + @((Join-Path $here "$tb.sv"), "$vivado\data\verilog\src\glbl.v") | Set-Content -Encoding ascii files.f
    & "$vivado\bin\xvlog.bat" --sv -i $here -f files.f
    if ($LASTEXITCODE) { throw "xvlog failed" }
    & "$vivado\bin\xelab.bat" -L unisims_ver $tb glbl -s tb -timescale 1ns/1ps
    if ($LASTEXITCODE) { throw "xelab failed" }
    & "$vivado\bin\xsim.bat" tb -R
    if ($LASTEXITCODE) { throw "xsim failed" }
} finally {
    Pop-Location
}
