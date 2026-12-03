// The gateware against the real chip: scum_top, driven through the behavioural FT2232H exactly
// as the PC drives it, wired pin for pin to SCuM-V26's own ChipTop RTL (scumv26/, generated with
// the taped-out design). Checks the serial TileLink link end to end, the address map and the
// registers: what reads back is the chip's RTL, not a model of it.
//
//   fpga/sim/run.ps1 -Chip
//
// The board as wired: CORE_RST -> reset_io (active high: the chip runs while it is low), BOOT_SEL
// -> custom_boot, CORE_GPIO <-> gpio_0_0, FPGA_UART_TX -> uart_0_rxd, uart_0_txd -> FPGA_UART_RX,
// and the seven serial TileLink pins. The chip's clock is an input of the RTL (on silicon it
// comes from its own oscillators); here it is CHIP_MHZ. TL_CLK reaches the FPGA PAD_NS late and
// the chip's outputs change TCO_NS after its edge, so the FPGA's falling-edge sampling is what
// keeps the link working. CORE_RST has R4's pull-up, so the chip sits in reset until the FPGA
// drives the pin low.
`timescale 1ns / 1ps
module tb_chip;
    import scum_regs_pkg::*;

    localparam real CHIP_MHZ = 20.0;
    localparam real PAD_NS = 4.0;
    localparam real TCO_NS = 3.0;

    logic clk100 = 0;
    always #5 clk100 = ~clk100;

    `include "tb_host.svh"

    // ---------------- the board ----------------
    wire vio_en, vbat_en, vdd_en, vddd_sw, vdda_sw, rf_sw, osc_in_sel;
    wire core_rst, boot_sel, core_gpio, clk_debug_mux, scan_clk, scan_in, scan_en, scan_sel,
         scan_rst, scan_out, tl_val_in, tl_dat_in, rdy_out, baseband_tx, baseband_rx, nfc_demod,
         nfc_dbg;
    wire tl_clk, tl_val_out, tl_dat_out, rdy_in;
    wire scl, sda, sdio, uart_tx, uart_rx;
    wire [2:0] led;
    wire [5:0] gpio;
    pullup (scl);
    pullup (sda);
    pullup (core_rst);     // R4
    pulldown (boot_sel);
    pulldown (core_gpio);

    logic vio_pg = 0;
    always @(posedge vio_en) begin
        #20_000;
        if (vio_en === 1'b1) vio_pg = 1;
    end
    always @(negedge vio_en) vio_pg = 0;
    logic powered = 0;     // the chip's I/O supply, VIO, is up
    always @(vio_pg) powered = vio_pg;

    scum_top dut (
        .CLK_100M(clk100), .CLK_BUF_1_P(1'b0), .CLK_BUF_1_N(1'b1),
        .FT_D(ft_d), .FT_RXF_N(rxf_n), .FT_TXE_N(txe_n), .FT_RD_N(rd_n), .FT_WR_N(wr_n),
        .FT_SIWU_N(),
        .VIO_EN(vio_en), .VBAT_EN(vbat_en), .VDD_EN(vdd_en),
        .VDDD_SW(vddd_sw), .VDDA_SW(vdda_sw), .RF_VDD_SW(rf_sw),
        .TELEM_ALERT(1'b1),
        .REG_VIO_PG(vio_pg), .REG_VBAT_PG(vbat_en), .REG_VDDD_PG(vdd_en), .REG_VDDA_PG(vdd_en),
        .REG_RF_VDD_PG(vdd_en), .REG_SYS_1V8_PG(1'b1), .REG_SYS_3V3_PG(1'b1),
        .REG_FPGA_1V8_PG(1'b1), .FPGA_GPIO(gpio),
        .TELEM_SCL(scl), .TELEM_SDA(sda), .OSC_IN_SEL(osc_in_sel),
        .CORE_RST(core_rst), .BOOT_SEL(boot_sel), .CORE_GPIO(core_gpio),
        .CLK_DEBUG_MUX(clk_debug_mux), .SCAN_CLK(scan_clk), .SCAN_IN(scan_in), .SCAN_EN(scan_en),
        .SCAN_SEL(scan_sel), .SCAN_RST(scan_rst), .SCAN_OUT(scan_out), .TL_CLK(tl_clk),
        .TL_VAL_IN(tl_val_in), .TL_DAT_IN(tl_dat_in), .RDY_OUT(rdy_out),
        .TL_VAL_OUT(tl_val_out), .TL_DAT_OUT(tl_dat_out), .RDY_IN(rdy_in),
        .BASEBAND_TX(baseband_tx), .BASEBAND_RX(baseband_rx), .NFC_DEMOD_MCU(nfc_demod),
        .NFC_MDM_DBG(nfc_dbg), .BTN_CHIP_RST(1'b1),
        .FPGA_UART_TX(uart_tx), .FPGA_UART_RX(uart_rx),
        .ADC_DCLK(1'b0), .ADC_nDCLK(1'b1), .ADC_D(10'd0), .ADC_CS(), .ADC_SCLK(), .ADC_RST(),
        .ADC_SDIO(sdio), .LED(led)
    );

    // ---------------- SCuM-V26 ----------------
    logic chip_clk = 0, rtc_clk = 0;
    always #(500.0 / CHIP_MHZ) chip_clk = ~chip_clk;
    always #500 rtc_clk = ~rtc_clk;     // ~1 MHz: the analog clock / 32 (Intra-Chip I/O sheet)
    wire c_in_ready, c_out_valid, c_out_bits, c_clk_out, c_txd;
    // the chip resets while it has no supply, then follows its reset pad
    wire c_reset = !powered || core_rst !== 1'b0;
    ChipTop chip (
        .uart_0_txd(c_txd), .uart_0_rxd(powered ? uart_tx : 1'b1),
        .gpio_0_0(core_gpio),
        .bm_clock_in(chip_clk), .bm_block_lo_div32_clock(chip_clk),
        .bm_block_data_rx_i_data(10'd0), .bm_block_data_rx_i_valid(1'b0),
        .custom_boot(boot_sel === 1'b1), .rtc_timer_clock_rtc_clock(rtc_clk),
        .reset_io(c_reset), .clock_uncore(chip_clk),
        .nfc_modem_data_fm_in(1'b0), .nfc_modem_fm_clock(chip_clk), .nfc_modem_tl_clock(chip_clk),
        .serial_tl_0_in_ready(c_in_ready), .serial_tl_0_in_valid(tl_val_in === 1'b1),
        .serial_tl_0_in_bits_phit(tl_dat_in === 1'b1), .serial_tl_0_out_ready(rdy_out === 1'b1),
        .serial_tl_0_out_valid(c_out_valid), .serial_tl_0_out_bits_phit(c_out_bits),
        .serial_tl_0_clock_out(c_clk_out)
    );
    // pads: the chip drives nothing without VIO; its outputs change TCO_NS after its clock edge
    // (inertial delays would swallow nothing here: every edge is a full chip period apart) and
    // TL_CLK reaches the FPGA PAD_NS later than the chip's own clock
    assign #(TCO_NS) rdy_in = powered ? c_in_ready : 1'bz;
    assign #(TCO_NS) tl_val_out = powered ? c_out_valid : 1'bz;
    assign #(TCO_NS) tl_dat_out = powered ? c_out_bits : 1'bz;
    assign #(PAD_NS) tl_clk = powered ? c_clk_out : 1'bz;
    assign uart_rx = powered ? c_txd : 1'b1;

    // The RTC's TimerCounter: does its reset ever assert (its power-up state is set in the test)
    bit tc_reset_seen = 0;
    always @(posedge chip.system.rtc_timer.rtcfrontend.timerCounter.reset) tc_reset_seen = 1;

    // ---------------- the test ----------------
    logic [31:0] v, got[];
    logic [31:0] pat[];
    realtime t_wait;

    task automatic check_words(string what, logic [31:0] got[], logic [31:0] want[]);
        foreach (want[i]) check($sformatf("%s [%0d]", what, i), got[i], want[i]);
    endtask

    initial begin
        #1000;
        $display("---- power the chip");
        rd(A_ID, v);           check("ID", v, ID_MAGIC);
        check("CORE_RST pulled high: chip held in reset", core_rst, 1);
        wr(A_RAIL_EN, 3'b111);
        wait (powered);
        // hold reset 200 us, as the board's 1 ms reset pulse comfortably does
        #200_000;
        check("CORE_RST idles high (FPGA): chip still in reset", c_reset, 1);
        // release the chip's reset: CORE_RST low
        wr(A_DUT_OUT, DUT_OUT_RESET & ~(1 << PIN_CORE_RST));
        check("CORE_RST low: chip out of reset", c_reset, 0);
        #20_000;  // the chip's reset synchronisers and the link's own reset

        $display("---- serial TileLink to the chip");
        #2_100_000;  // two of the counter's 1 ms windows: the first only sets its reference
        rd(A_TL_CLK_KHZ, v);   check_range("TL_CLK_KHZ (the chip's 20 MHz)", v, 19_990, 20_010);
        wr(A_TL_CTRL, 1);
        #2000;
        tsi_read(64'hA000, 2, got);
        check_words("tuning reset values 0xA000", got, '{32'h007F_0840, 32'h000F_1500});
        tsi_read(64'h1_0000, 4, got);
        check_words("boot ROM 0x10000", got, '{32'h0000_0517, 32'h0405_0513, 32'h3055_1073, 32'h3010_22F3});
        // a write reaches the chip's analog-facing outputs, masked to each field's width
        tsi_write(64'hA000, '{32'h00B0_5AA1});
        tsi_read(64'hA000, 1, got);
        check("tuning 0xA000 after write (fields masked)", got[0], 32'h0030_5A21);
        check("chip pin dig_tune_out", chip.scumvtuning_block_oscillator_tuneOut_dig, 7'h30);
        check("chip pin adc_tune_out_fine", chip.scumvtuning_block_oscillator_tuneOut_adc_fine, 8'h5A);
        check("chip pin adc_tune_out_coarse", chip.scumvtuning_block_oscillator_tuneOut_adc_coarse, 7'h21);
        // the 64 KiB scratchpad: one command of 64 words each way, crossing several beats
        pat = new[64];
        foreach (pat[i]) pat[i] = 32'h5C0D_0000 + i * 32'h0101_0003;
        tsi_write(64'h8000_0100, pat);
        tsi_read(64'h8000_0100, 64, got);
        check_words("scratchpad 0x80000100", got, pat);
        tsi_read(64'h8000_FFF8, 2, got);  // the last two words of the scratchpad
        tsi_write(64'h8000_FFF8, '{32'hFEED_0001, 32'hFEED_0002});
        tsi_read(64'h8000_FFF8, 2, got);
        check_words("scratchpad top words", got, '{32'hFEED_0001, 32'hFEED_0002});

        $display("---- the chip's GPIO and UART, seen from the FPGA's pins");
        tsi_write(64'h1001_000C, '{32'h1});   // output_value
        tsi_write(64'h1001_0008, '{32'h1});   // output_en
        tsi_read(64'h1001_0008, 1, got);      // make sure both writes have landed
        rd(A_DUT_IN, v);       check("CORE_GPIO high, driven by the chip", v[PIN_CORE_GPIO], 1);
        tsi_write(64'h1001_000C, '{32'h0});
        tsi_read(64'h1001_000C, 1, got);
        rd(A_DUT_IN, v);       check("CORE_GPIO low, driven by the chip", v[PIN_CORE_GPIO], 0);
        tsi_write(64'h1001_0008, '{32'h0});
        // the chip's UART at 1 Mbaud: div = 20 MHz / 1 MHz - 1; the FPGA's at UART_DIV 100
        wr(A_UART_DIV, 100);
        tsi_write(64'h1002_0018, '{32'd19});  // div
        tsi_write(64'h1002_0008, '{32'h1});   // txen
        tsi_write(64'h1002_0000, '{32'h53});  // 'S'
        tsi_write(64'h1002_0000, '{32'h56});  // 'V'
        // TSI acknowledges no write, so wait for the bytes rather than a fixed time
        t_wait = $realtime;
        do rd(A_UART_STATUS, v);
        while (v[UART_STATUS_RX_COUNT +: 12] < 2 && $realtime - t_wait < 200_000);
        check("FPGA UART received 2 bytes", v[UART_STATUS_RX_COUNT +: 12], 2);
        rd(A_UART_RX, v);      check("byte 0 from the chip's UART", v, 32'h153);
        rd(A_UART_RX, v);      check("byte 1 from the chip's UART", v, 32'h156);

        $display("---- RTC timer");
        // The RTC's TimerCounter is never reset (V26 RTL: its reset Synchronizer is reset by the
        // signal it synchronises, so its output stays 0), so on silicon its counter and prescale
        // divider power up random; TASKS_CLEAR recovers the counter. The TASKS_* registers are
        // levels: START counts while 1, CLEAR holds the counter at 0.
        check("chip RTL: RTC TimerCounter never saw a reset (known V26 bug)", tc_reset_seen, 0);
        // So in simulation its registers are still X. Give them silicon-like power-up values (the
        // divider a few ticks from wrapping) now that the prescaler has crossed into the RTC
        // clock: set any earlier, the X prescaler turns the divider X again and it never resolves.
        chip.system.rtc_timer.rtcfrontend.timerCounter.counter = 32'h1234_5678;
        chip.system.rtc_timer.rtcfrontend.timerCounter.internal_counter = 12'hFFD;
        // Each TASKS level reaches the counter through a 32-deep async queue written every bus
        // clock and drained one entry per RTC clock, so a change lands ~32 RTC clocks later.
        tsi_write(64'h5004, '{32'h1});        // TASKS_CLEAR = 1
        #100_000;
        tsi_write(64'h5004, '{32'h0});        // TASKS_CLEAR = 0
        #100_000;
        tsi_read(64'h5010, 1, got);
        check("RTC COUNTER 0 after TASKS_CLEAR", got[0], 0);
        tsi_write(64'h5000, '{32'h1});        // TASKS_START = 1
        #100_000;
        tsi_read(64'h5010, 1, got);
        v = got[0];
        #300_000;
        tsi_read(64'h5010, 1, got);
        // the two samples are 300 us plus one TSI read (~40 us through the FIFO model) apart
        check_range("RTC ticks in 300 us + a read at 1 MHz (prescaler 0)", got[0] - v, 300, 350);
        tsi_write(64'h5000, '{32'h0});        // TASKS_START = 0 stops it
        #100_000;
        tsi_read(64'h5010, 1, got);
        v = got[0];
        #300_000;
        tsi_read(64'h5010, 1, got);
        check("RTC COUNTER holds after TASKS_START = 0", got[0], v);

        $display("---- reset from the FPGA");
        wr(A_DUT_OUT, DUT_OUT_RESET);         // CORE_RST high again
        #200_000;
        check("CORE_RST high resets the chip", c_reset, 1);
        wr(A_DUT_OUT, DUT_OUT_RESET & ~(1 << PIN_CORE_RST));
        #20_000;
        wr(A_TL_CTRL, 0);                     // restart the host with the chip
        wr(A_TL_CTRL, 1);
        #2000;
        tsi_read(64'hA000, 1, got);
        check("tuning back to reset after a chip reset", got[0], 32'h007F_0840);

        check("FT2232H strobe timing errors", timing_errors, 0);
        if (fails == 0) $display("ALL %0d CHECKS PASSED", checks);
        else $display("%0d OF %0d CHECKS FAILED", fails, checks);
        $finish;
    end

    initial begin
        #40_000_000;
        $display("TIMEOUT");
        $finish;
    end
endmodule
