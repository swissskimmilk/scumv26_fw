// Behavioural stand-ins for the two TSMC16 pad cells SCuM-V26's I/O cells wrap
// (Tstech16Digital*IOCell_*.v in scumv26/). The chip's own simulation links the foundry models;
// these are written from the port comments in those wrappers only, no PDK file:
//   I   output value to the pad, driven while OEN is low
//   C   input value from the pad, valid while IE is high (0 otherwise)
//   PU / PD weak pull-up / pull-down; DS*, ST, RTE do not change the logic.
module PDDWUWSWCDGS_H (
    output wire C,
    input  wire DS0, DS1, DS2, DS3,
    input  wire I,
    input  wire IE,
    input  wire OEN,
    inout  wire PAD,
    input  wire PU, PD, ST, RTE
);
    assign PAD = OEN ? 1'bz : I;
    assign (weak1, weak0) PAD = PU ? 1'b1 : PD ? 1'b0 : 1'bz;
    assign C = IE ? PAD : 1'b0;
endmodule

module PDDWUWSWCDGS_V (
    output wire C,
    input  wire DS0, DS1, DS2, DS3,
    input  wire I,
    input  wire IE,
    input  wire OEN,
    inout  wire PAD,
    input  wire PU, PD, ST, RTE
);
    assign PAD = OEN ? 1'bz : I;
    assign (weak1, weak0) PAD = PU ? 1'b1 : PD ? 1'b0 : 1'bz;
    assign C = IE ? PAD : 1'b0;
endmodule
