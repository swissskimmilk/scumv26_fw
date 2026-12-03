// Shared by the testbenches: a behavioural FT2232H (async 245 FIFO, channel B) and the host
// protocol tasks (wr, rd, send, recv, check). `include it inside the testbench module; it
// needs scum_regs_pkg imported.

    // ---------------- FT2232H model ----------------
    // PC -> FPGA bytes wait in to_fpga; FPGA -> PC bytes land in from_fpga.
    byte unsigned to_fpga[$], from_fpga[$];
    logic rxf_n = 1, txe_n = 0, rd_n, wr_n;
    wire [7:0] ft_d;
    logic [7:0] ft_drive;
    logic ft_drive_en = 0;
    assign ft_d = ft_drive_en ? ft_drive : 8'bz;
    realtime rd_fall, wr_fall, d_change;
    int timing_errors = 0;
    bit armed = 0;          // ignore the X-to-1 edges on RD#/WR# before the FPGA leaves reset
    initial #500 armed = 1;

    // RXF# low while a byte waits; high for a 50 ns precharge after each RD#.
    always begin
        rxf_n = 1;
        wait (to_fpga.size() > 0);
        rxf_n = 0;
        @(posedge rd_n);
        #50;
    end
    always @(negedge rd_n) if (armed) begin
        rd_fall = $realtime;
        if (to_fpga.size() == 0) begin
            $display("ERROR %0t: RD# with RXF# high", $time);
            timing_errors++;
        end
        #10 begin ft_drive = to_fpga[0]; ft_drive_en = 1; end  // RD# to data <= 14 ns
    end
    always @(posedge rd_n) if (armed) begin
        if ($realtime - rd_fall < 30.0) begin
            $display("ERROR %0t: RD# low only %0.1f ns", $time, $realtime - rd_fall);
            timing_errors++;
        end
        ft_drive_en = 0;
        void'(to_fpga.pop_front());
    end
    always @(ft_d) if (!ft_drive_en) d_change = $realtime;
    always @(negedge wr_n) if (armed) begin
        wr_fall = $realtime;
        if ($realtime - d_change < 5.0) begin
            $display("ERROR %0t: data changed %0.1f ns before WR#", $time, $realtime - d_change);
            timing_errors++;
        end
    end
    always @(posedge wr_n) if (armed) begin : wr_rise
        logic [7:0] got;
        got = ft_d;
        if ($realtime - wr_fall < 30.0) begin
            $display("ERROR %0t: WR# low only %0.1f ns", $time, $realtime - wr_fall);
            timing_errors++;
        end
        from_fpga.push_back(got);
        #4 if (ft_d !== got) begin
            $display("ERROR %0t: data not held after WR#", $time);
            timing_errors++;
        end
    end

    // ---------------- host side ----------------
    int fails = 0, checks = 0;

    task automatic check(string what, logic [31:0] got, logic [31:0] want);
        checks++;
        if (got !== want) begin
            fails++;
            $display("FAIL %-44s got 0x%08h want 0x%08h", what, got, want);
        end else $display("pass %-44s 0x%08h", what, got);
    endtask

    task automatic check_range(string what, longint got, longint lo, longint hi);
        checks++;
        if (got < lo || got > hi) begin
            fails++;
            $display("FAIL %-44s got %0d want %0d..%0d", what, got, lo, hi);
        end else $display("pass %-44s %0d", what, got);
    endtask

    task automatic send(byte unsigned b[]);
        foreach (b[i]) to_fpga.push_back(b[i]);
    endtask

    task automatic recv(int n, output byte unsigned b[]);
        b = new[n];
        for (int i = 0; i < n; i++) begin
            wait (from_fpga.size() > 0);
            b[i] = from_fpga.pop_front();
        end
    endtask

    task automatic wr(logic [15:0] a, logic [31:0] d);
        byte unsigned r[];
        send('{CMD_WRITE, a[7:0], a[15:8], d[7:0], d[15:8], d[23:16], d[31:24]});
        recv(1, r);
        if (r[0] != ACK) begin
            fails++;
            $display("FAIL write 0x%04h: reply 0x%02h, not K", a, r[0]);
        end
    endtask

    task automatic rd(logic [15:0] a, output logic [31:0] d);
        byte unsigned r[];
        send('{CMD_READ, a[7:0], a[15:8]});
        recv(4, r);
        d = {r[3], r[2], r[1], r[0]};
    endtask


    // TSI through TL_TX / TL_RX, as scum.py sends it: cmd (0 read, 1 write), address low,
    // high, word count - 1 low, high, then a write's data words; a read answers its words.
    task automatic tsi_cmd(logic [31:0] cmd, logic [63:0] addr, int n);
        wr(A_TL_TX, cmd);
        wr(A_TL_TX, addr[31:0]);
        wr(A_TL_TX, addr[63:32]);
        wr(A_TL_TX, 32'(n - 1));
        wr(A_TL_TX, 32'(longint'(n - 1) >> 32));
    endtask

    task automatic tsi_write(logic [63:0] addr, logic [31:0] words[]);
        tsi_cmd(1, addr, words.size());
        foreach (words[i]) wr(A_TL_TX, words[i]);
    endtask

    task automatic tsi_read(logic [63:0] addr, int n, output logic [31:0] got[]);
        logic [31:0] s;
        byte unsigned b[];
        tsi_cmd(0, addr, n);
        do rd(A_TL_STATUS, s); while (s[TL_STATUS_RX_WORDS +: 12] < n);
        send('{CMD_BURST, A_TL_RX[7:0], A_TL_RX[15:8], 8'(n), 8'(n >> 8), 8'd0, 8'd0});
        recv(4 * n, b);
        got = new[n];
        foreach (got[i]) got[i] = {b[4*i+3], b[4*i+2], b[4*i+1], b[4*i]};
    endtask
