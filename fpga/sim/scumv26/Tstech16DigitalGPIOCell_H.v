
module Tstech16DigitalGPIOCell_H(
    inout pad,
    output i,
    input ie,
    input o,
    input oe,
    input ds,
    input pue);
  wire ana_io_1v8;
  PDDWUWSWCDGS_H iocell(
    .C(i),        // input value from pad (to core)
    .DS0(1'b1),  // driving strength
    .DS1(1'b1),
    .DS2(1'b1),
    .DS3(1'b1),
    .I(o),       // output value to pad (from core)
    .IE(!ie),   // input enable
    .OEN(!oe),   // output enable
    .PAD(pad),   // pad signal
    .PU(!pue),   // pull-up enable
    .PD(1'b0),   // pull-down enable
    .ST(1'b0),   // Schmitt trigger enable
    .RTE(1'b0)   // retention signal bus
  );
endmodule