// See LICENSE for license details

`timescale 1ns/1ps

// Defaults are required for Vivado to read this as Verilog (.v) for the ScumConfig FPGA build;
// every instance overrides both parameters.
module AnalogConst #(parameter CONST = 0, parameter WIDTH = 1) (
    output [WIDTH-1:0] io
);

    assign io = CONST;

endmodule