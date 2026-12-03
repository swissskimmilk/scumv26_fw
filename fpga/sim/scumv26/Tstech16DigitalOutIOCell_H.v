
module Tstech16DigitalOutIOCell_H(
    output pad,
    input o,
    input oe);
  wire ana_io_1v8;
  PDDWUWSWCDGS_H iocell(
    .C(),        // input value from pad (to core)
    .DS0(1'b1),  // driving strength
    .DS1(1'b1),
    .DS2(1'b1),
    .DS3(1'b1),
    .I(o),       // output value to pad (from core)
    .IE(1'b0),   // input enable
    .OEN(!oe),   // output enable
    .PAD(pad),   // pad signal
    .PU(1'b0),   // pull-up enable
    .PD(1'b0),   // pull-down enable
    .ST(1'b0),   // Schmitt trigger enable
    .RTE(1'b0)   // retention signal bus
  );
endmodule