// Serial TileLink (block 0x07): the FPGA's end of the DUT's 1-bit serial TileLink port.
//
// The link itself is testchipip's SerialRAM, generated with SCuM-V26 (ScumConfig; rtl/serialtl/,
// unedited), the host model the chip's own RTL simulation talks to. So the bits on the wire are
// the chip's by construction; nothing here knows the frame format. The PC drives SerialRAM's
// TSI port (testchipip's TSIToTileLink: 32-bit words cmd, address, count - 1, data) through two
// FIFOs, TL_TX and TL_RX.
//
// The DUT drives TL_CLK and SerialRAM runs on its rising edges, as in the chip's test harness.
// Each direction is one bit wide with ready/valid, and a phit moves on a rising edge where both
// are high:
//   to the DUT:   TL_VAL_IN, TL_DAT_IN (ours)   and RDY_IN (the DUT's)
//   from the DUT: TL_VAL_OUT, TL_DAT_OUT (the DUT's) and RDY_OUT (ours)
// Our TL_CLK arrives late through the pad and BUFG, so the DUT's three outputs are sampled on
// the falling edge before, in the middle of their bit: that copy is exactly what the DUT shows at
// the next rising edge, so SerialRAM sees the handshake the DUT sees. Ours change just after
// our rising edge and have the rest of the period to reach the DUT.
//
// TL_CTRL.EN off holds SerialRAM in reset and both FIFOs empty, and works without TL_CLK.
module tl_host
    import scum_regs_pkg::*;
(
    input  logic        clk,
    input  logic        rst,
    input  logic [15:0] bus_addr,
    input  logic [31:0] bus_wdata,
    input  logic        bus_wr,
    input  logic        bus_rd,
    output logic [31:0] rdata,
    input  logic        tick_ms,
    output logic        en,          // the host owns the TileLink pads
    // the link, through a BUFG
    input  logic        tclk,
    output logic        val_to_dut,  // TL_VAL_IN
    output logic        dat_to_dut,  // TL_DAT_IN
    input  logic        rdy_dut,     // RDY_IN
    input  logic        val_dut,     // TL_VAL_OUT
    input  logic        dat_dut,     // TL_DAT_OUT
    output logic        rdy_to_dut   // RDY_OUT
);
    localparam int CW = $clog2(TL_FIFO) + 1;
    wire sel = bus_addr[15:8] == A_TL_CTRL[15:8];

    // ================= system clock: registers =================
    logic arst = 1'b1;
    always_ff @(posedge clk) begin
        if (rst) en <= 1'b0;
        else if (bus_wr && sel && bus_addr == A_TL_CTRL) en <= bus_wdata[TL_CTRL_EN];
        arst <= rst || !en;
    end

    // ================= the FIFOs: TSI words =================
    logic [31:0] tx_word, rx_head;
    logic tx_pop, tx_empty, rx_empty, rx_full;
    logic [31:0] rx_word;
    logic rx_push;
    logic [CW-1:0] tx_wcount, rx_rcount, tx_rcount_unused, rx_wcount_unused;
    async_fifo #(.W(32), .DEPTH(TL_FIFO)) u_txf (
        .arst, .wclk(clk), .wr(bus_wr && sel && bus_addr == A_TL_TX && en), .wdata(bus_wdata),
        .wfull(), .wcount(tx_wcount),
        .rclk(tclk), .rd(tx_pop), .rdata(tx_word), .rempty(tx_empty), .rcount(tx_rcount_unused)
    );
    wire rx_rd = bus_rd && sel && bus_addr == A_TL_RX;
    async_fifo #(.W(32), .DEPTH(TL_FIFO)) u_rxf (
        .arst, .wclk(tclk), .wr(rx_push), .wdata(rx_word), .wfull(rx_full), .wcount(rx_wcount_unused),
        .rclk(clk), .rd(rx_rd), .rdata(rx_head), .rempty(rx_empty), .rcount(rx_rcount)
    );

    // ================= TL_CLK: SerialRAM =================
    (* ASYNC_REG = "TRUE" *) logic [1:0] trst_s = '1;
    always_ff @(posedge tclk or posedge arst)
        if (arst) trst_s <= '1;
        else trst_s <= {trst_s[0], 1'b0};
    wire trst = trst_s[1];

    // the DUT's outputs, sampled mid-bit
    (* IOB = "TRUE" *) logic val_dut_n = 1'b0, dat_dut_n = 1'b0, rdy_dut_n = 1'b0;
    always_ff @(negedge tclk) begin
        val_dut_n <= val_dut;
        dat_dut_n <= dat_dut;
        rdy_dut_n <= rdy_dut;
    end

    logic tsi_in_ready, tsi_out_valid;
    logic ser_in_ready, ser_out_valid, ser_out_bits;
    SerialRAM u_ram (
        .clock(tclk), .reset(trst),
        .io_ser_in_ready(ser_in_ready), .io_ser_in_valid(val_dut_n && !trst),
        .io_ser_in_bits_phit(dat_dut_n),
        .io_ser_out_ready(rdy_dut_n), .io_ser_out_valid(ser_out_valid),
        .io_ser_out_bits_phit(ser_out_bits),
        .io_tsi_in_ready(tsi_in_ready), .io_tsi_in_valid(!tx_empty && !trst), .io_tsi_in_bits(tx_word),
        .io_tsi_out_ready(!rx_full && !trst), .io_tsi_out_valid(tsi_out_valid), .io_tsi_out_bits(rx_word)
    );
    assign tx_pop = tsi_in_ready && !tx_empty && !trst;
    assign rx_push = tsi_out_valid && !rx_full && !trst;
    // nothing leaves the FPGA while SerialRAM is in reset
    assign val_to_dut = ser_out_valid && !trst;
    assign dat_to_dut = ser_out_bits;
    assign rdy_to_dut = ser_in_ready && !trst;

    // TL_CLK monitor: a Gray-coded cycle count for the system clock to difference every ms
    logic [15:0] tcnt = '0, tgray = '0;
    always_ff @(posedge tclk) begin
        tcnt <= tcnt + 1'b1;
        tgray <= tcnt ^ (tcnt >> 1);
    end

    // ================= system clock: status and reads =================
    (* ASYNC_REG = "TRUE" *) logic [15:0] g0 = '0, g1 = '0;
    logic [15:0] gbin, gprev = '0, khz = '0;
    always_comb begin
        gbin[15] = g1[15];
        for (int i = 14; i >= 0; i--) gbin[i] = gbin[i + 1] ^ g1[i];
    end

    always_ff @(posedge clk) begin
        g0 <= tgray;
        g1 <= g0;
        if (tick_ms) begin
            khz <= gbin - gprev;
            gprev <= gbin;
        end
    end

    always_ff @(posedge clk) begin
        rdata <= '0;
        if (bus_rd && sel)
            case (bus_addr)
                A_TL_CTRL:   rdata <= 32'(en);
                A_TL_RX:     rdata <= rx_empty ? '0 : rx_head;
                A_TL_STATUS: rdata <= {tx_wcount != 0, 3'b0,
                                       12'(TL_FIFO - tx_wcount), 4'b0, 12'(rx_rcount)};
                A_TL_CLK_KHZ: rdata <= 32'(khz);
                default: ;
            endcase
    end
endmodule
