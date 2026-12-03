
module Tstech16DigitalInIOCell_V(
    input pad,
    output i,
    input ie);
  wire ana_io_1v8;
  PDDWUWSWCDGS_V iocell(
    .C(i),       // input value from pad (to core)
    .DS0(1'b1),  // driving strength
    .DS1(1'b1),
    .DS2(1'b1),
    .DS3(1'b1),
    .I(1'b0),    // output value to pad (from core)
    .IE(ie),     // input enable
    .OEN(1'b1),  // output enable
    .PAD(pad),   // pad signal
    .PU(1'b0),   // pull-up enable
    .PD(1'b0),   // pull-down enable
    .ST(1'b0),   // Schmitt trigger enable
    .RTE(1'b0)   // retention signal bus
  );
endmodule