package baseband

import chisel3._
import chisel3.{withClock => withNewClock}
import chisel3.util._
import org.chipsalliance.cde.config._
import freechips.rocketchip.prci._
import freechips.rocketchip.diplomacy._
import freechips.rocketchip.regmapper._
import freechips.rocketchip.interrupts._
import freechips.rocketchip.tilelink._
import fixedpoint._
import fixedpoint.{fromIntToBinaryPoint}
// import testchipip.util.{ClockedIO}

import ee290cdma._
import modem._
import freechips.rocketchip.prci.ClockSinkParameters

case class BasebandModemParams (
  address: BigInt = 0x8000,
  paddrBits: Int = 32,
  maxReadSize: Int = 258,
  adcBits: Int = 10,
  adcQueueDepth: Int = 2,
  cmdQueueDepth: Int = 4,
  modemQueueDepth: Int = 256,
  asyncQueueDepth: Int = 16,
  adcClockTuningAsyncQueueDepth: Int = 4,
  cyclesPerSymbol: Int = 10,
  samplesPerSymbol: Int = 20,
  interruptMessageQueueDepth: Int = 1,
  loadBLECoefficients: Boolean = true,
)

case object BasebandModemKey extends Field[Option[BasebandModemParams]](None)

class BasebandModemAnalogIO(params: BasebandModemParams) extends Bundle {
  val intra = new BasebandModemIntraIO(params)
  val bump = new BasebandModemBumpIO(params)
}

class BasebandModemIntraIO(params: BasebandModemParams) extends Bundle {
 // val lo_div8_clock = Input(Bool())
  val lo_div32_clock = Input(Bool())
  val data = new modem.ModemAnalogIO(params) // problematic wires come from this
  // want data to not carry any tuning bits

  val tuning = new modem.ModemTuningIO
}

class BasebandModemBumpIO(params: BasebandModemParams) extends Bundle {
  val offChipMode = new Bundle {
    val rx = Output(Bool())
    val tx = Output(Bool())
  }
}

trait HasBasebandModemAnalogIO {
  def io: BasebandModemAnalogIO
}

class BasebandModemCommand extends Bundle {
  val inst = new Bundle {
    val primaryInst = UInt(4.W)
    val secondaryInst = UInt(4.W)
    val data = UInt(24.W)
  }
  val additionalData = UInt(32.W)
}

class BasebandModemStatus extends Bundle {
  val status0 = UInt(32.W)
  val status1 = UInt(32.W)
  val status2 = UInt(32.W)
  val status3 = UInt(32.W)
  val status4 = UInt(64.W)
}

class BasebandModemInterrupts extends Bundle {
  val rxError = Bool()
  val rxStart = Bool()
  val rxFinish = Bool()
  val txError = Bool()
  val txFinish = Bool()
}

class BasebandModemMessagesIO extends Bundle {
  val rxErrorMessage = Decoupled(UInt(32.W))
  val rxFinishMessage = Decoupled(UInt(32.W))
  val txErrorMessage = Decoupled(UInt(32.W))
}

class BasebandModemBackendIO extends Bundle {
  val cmd = Decoupled(new BasebandModemCommand)
  val lutCmd = Valid(new ModemLUTCommand)
  val firCmd = Valid(new FIRCoefficientChangeCommand)
  val status = Input(new BasebandModemStatus)
  val interrupt = Input(new BasebandModemInterrupts)
  val messages = Flipped(new BasebandModemMessagesIO)
  val ifCounter = Flipped(new ModemIFCounterStateIO)
  // val adcClockTuning = Flipped(new ModemADCClockTuningStateIO)
  val adc_debug = Flipped(new adcDebugIO)
  val lo_counter = Input(UInt(64.W))
  val adcClockCounter = Flipped(new ModemADCClockCounterIO)
}
// class BasebandModemFrontend(params: BasebandModemParams, beatBytes: Int)(implicit p: Parameters)
//   extends TLRegisterRouter(
//     params.address, "baseband", Seq("ucbbar, riscv"),
//     beatBytes = beatBytes, interrupts = 6)( // TODO: Interrupts and compatible list
//       new TLRegBundle(params, _) with BasebandModemFrontendBundle)(
//       new TLRegModule(params, _, _) with BasebandModemFrontendModule)
class BasebandModemFrontend(val params: BasebandModemParams, beatBytes: Int)(implicit p: Parameters)
    extends RegisterRouter(RegisterRouterParams("baseband", Seq("ucbbar, riscv"),
      params.address, beatBytes= beatBytes))
    with HasTLControlRegMap
    with HasInterruptSources{
  override def nInterrupts = 6
  def tlRegmap(mapping: RegField.Map*): Unit = regmap(mapping:_*)
  override lazy val module = new BasebandModemFrontendModuleImp(this)
}

class BasebandModemFrontendModuleImp(outer: BasebandModemFrontend) (implicit p: Parameters) extends LazyModuleImp(outer) {
 val params = outer.params

 val io = IO(new Bundle {
  val back = new BasebandModemBackendIO
  val tuning = new ModemTuningIO
  val tuningControl = Output(new ModemTuningControl(params))
})

  // Assertions for RegMap Parameter Correctness somehow this fails
  assert(params.adcBits <= 10, s"ADC bits set to ${params.adcBits}, must less than or equal to 8")

  // Instruction from processor
  val inst = Wire(new DecoupledIO(UInt(32.W)))
  // inst.valid := false.B
  // inst.bits := 0.U
  val additionalData = Reg(UInt(32.W))

  // Writing to the instruction triggers the command to be valid.
  // So if you wish to set data you write that first then write inst
  inst.ready := io.back.cmd.ready
  io.back.cmd.bits.additionalData := additionalData
  io.back.cmd.bits.inst.primaryInst := inst.bits(3, 0)
  io.back.cmd.bits.inst.secondaryInst := inst.bits(7, 4)
  io.back.cmd.bits.inst.data := inst.bits(31, 8)
  io.back.cmd.valid := inst.valid

  // LUT set instruction from processor
  val lutCmd = Wire(new DecoupledIO(UInt(32.W)))
  lutCmd.ready := true.B
  io.back.lutCmd.bits.lut := lutCmd.bits(3, 0)
  io.back.lutCmd.bits.address := lutCmd.bits(9, 4)
  io.back.lutCmd.bits.value := lutCmd.bits(31, 10)
  io.back.lutCmd.valid := lutCmd.valid

  //FIR filter reprogramming instruction
  val firCmd = Wire(new DecoupledIO(UInt(32.W)))
  firCmd.ready := true.B
  io.back.firCmd.bits.fir := firCmd.bits(3, 0)
  io.back.firCmd.bits.coeff := firCmd.bits(9, 4)
  io.back.firCmd.bits.value := firCmd.bits(31, 10)
  io.back.firCmd.valid := firCmd.valid


  // adcclockcounter
  val adcClockCounter_restart = RegInit(true.B)
  val adcClockCounter_mode = RegInit(0.U(1.W))
  val adcClockCounter_duration = RegInit(0.U(8.W))
  io.back.adcClockCounter.input.restart := adcClockCounter_restart
  io.back.adcClockCounter.input.mode := adcClockCounter_mode
  io.back.adcClockCounter.input.duration := adcClockCounter_duration
  


  
  val debug_enable = RegInit(false.B)

  val i_vga_gain_ctrl = RegInit(0.U(12.W))
  val i_vgaAtten_reset = RegInit(false.B)
  val i_vgaAtten_useAGC = RegInit(false.B)

  io.tuning.rx.vga1g := i_vga_gain_ctrl(3, 0)
  io.tuning.rx.vga2g := i_vga_gain_ctrl(7, 4)
  io.tuning.rx.vga3g := i_vga_gain_ctrl(11, 8)

  // TODO verify initial values
  val i_vgaAtten_sampleWindow = RegInit(22.U(10.W))
  val i_vgaAtten_idealPeakToPeak = RegInit(math.pow(2, params.adcBits - 1).toInt.U(params.adcBits.W))
  val i_vgaAtten_toleranceP2P = RegInit(10.U(10.W))
  val i_vgaAtten_gainInc = RegInit(1.U(10.W))
  val i_vgaAtten_gainDec = RegInit(4.U(10.W))



  val i_DCO_useDCO = RegInit(false.B)
  val i_DCO_reset = RegInit(false.B)
  val i_DCO_gain = RegInit(32.U(8.W))


  // Only stage 2 VGA is tunable
  // val i_current_dac_vga_s2 = RegInit(0.U(6.W))
//  val q_current_dac_vga_s2 = RegInit(0.U(6.W))

  // Current DAC for VCO
  val current_dac_vco = RegInit(0.U(6.W))

  // val mux_dbg_in = RegInit(0.U(10.W))
  // val mux_dbg_out = RegInit(0.U(10.W))

  // RF block enable signals default to low
  // Receiver circuits + LNA switched on only in RX mode
  // val enable_i_mix = RegInit(false.B)
  // val enable_i_buf = RegInit(false.B)
  // val enable_i_vga = RegInit(false.B)
 // val enable_i_bpf = RegInit(false.B)
  val enable_rx_aabuf  = RegInit(false.B)
  val enable_rx_aadiv  = RegInit(false.B)
  val enable_rx_adc    = RegInit(false.B)
  val enable_rx_bbck   = RegInit(false.B)
  val enable_rx_lobuf  = RegInit(false.B)
  val enable_rx_mxdiv2 = RegInit(false.B)
  val enable_rx_vga    = RegInit(false.B)

  val enable_tx_div2   = RegInit(false.B)
  val enable_tx_lobuf  = RegInit(false.B)
  val enable_tx_pa     = RegInit(false.B)

  val enable_vco_en    = RegInit(false.B) 
  val enable_vco_enmod = RegInit(false.B)


  val tstmux_en      = RegInit(false.B)
  val tstmux_bufmode = RegInit(false.B)
  val tstmux_sigsel  = RegInit(false.B)
  

  // New RX Tuning Registers
  val rx_aa_is1  = RegInit(0.U(3.W))
  val rx_aa_is2  = RegInit(0.U(3.W))
  val rx_aafs    = RegInit(false.B)
  val rx_aag     = RegInit(0.U(2.W))
  val rx_adcdel  = RegInit(0.U(3.W))
  val rx_adcicmp = RegInit(0.U(3.W))
  val rx_adcpw   = RegInit(0.U(3.W))
  val rx_gmx     = RegInit(0.U(2.W))

  // New TX / Test Registers
  val tx_po        = RegInit(0.U(3.W))
  val tx_vco_ivco  = RegInit(0.U(4.W)) // Or 8.U for mid-scale bias
  val tx_vco_filt  = RegInit(false.B)
  val test_ctrl    = RegInit(0.U(32.W))

  val test_bufmode = RegInit(false.B)
  val test_en      = RegInit(false.B)
  val test_sigsel  = RegInit(0.U(4.W))

  val agc_control_sop = RegInit(0.U(1.W))
  val agc_control_eop = RegInit(0.U(1.W))


  // VCO LO stays on all the time
  // val enable_rx1 = RegInit(false.B)
  // val enable_rx2 = RegInit(false.B)
  // val enable_vco_lo = RegInit(true.B)   // VCO LO stays on all the time
  // val enable_ext_lo = RegInit(false.B)
  // val enable_pa = RegInit(false.B)

  val rxErrorMessage = Wire(new DecoupledIO(UInt(32.W)))
  val rxFinishMessage = Wire(new DecoupledIO(UInt(32.W)))
  val txErrorMessage = Wire(new DecoupledIO(UInt(32.W)))

  val ifCounter_ifTickThreshold = RegInit(0.U(32.W))
  val ifCounter_control_restartCounter = RegInit(false.B)

  io.back.ifCounter.input.ifTickThreshold := ifCounter_ifTickThreshold
  io.back.ifCounter.input.control.restartCounter := ifCounter_control_restartCounter

  rxErrorMessage <> io.back.messages.rxErrorMessage
  rxFinishMessage <> io.back.messages.rxFinishMessage
  txErrorMessage <> io.back.messages.txErrorMessage
  // adc debug
  val adc_valid = RegInit(false.B)
  val adc_bits = RegInit(0.U(64.W))
  // val adc_sel = RegInit(0.U(3.W))
  // adc_debug := io.tuning.adc_debug
when (~io.back.adc_debug.valid) {
  // io.tuning.adc_debug.adc_bits := adc_bits
  adc_bits := io.back.adc_debug.adc_bits
  // io.tuning.adc_debug.adc_sel := adc_sel
}
  adc_valid := io.back.adc_debug.valid
  
  val adc_clock_ticks = RegInit(0.U(32.W))
  adc_clock_ticks := io.back.adcClockCounter.output.adc_ticks_counter
  
 // val lo_counter = RegInit(0.U(64.W))
  // val adcClockTuning_restart = RegInit(true.B)
  // val adcClockTuning_mode = RegInit(0.U(1.W))
  // val adcClockTuning_duration = RegInit(0.U(8.W))
  // val adcClockTuning_k_p = RegInit(0.U(32.W))
  // val adcClockTuning_k_i = RegInit(0.U(32.W))
  // val adcClockTuning_k_p_fixed = Wire(FixedPoint(32.W, 30.BP))
  // val adcClockTuning_k_i_fixed = Wire(FixedPoint(32.W, 30.BP))
  // adcClockTuning_k_p_fixed := adcClockTuning_k_p.asFixedPoint(30.BP)
  // adcClockTuning_k_i_fixed := adcClockTuning_k_i.asFixedPoint(30.BP)
  // val adcClockTuning_p_control_only = RegInit(true.B)
  // val adcClockTuning_nominal_adc_clock_freq = RegInit(0.U(32.W))

  val pwr_tuning = RegInit(32.U(10.W))
  
  val i_mux_ctrl = RegInit(1.U(2.W))


  // adc_debug fill logic

  // io.back.adcClockTuning.input.restart := adcClockTuning_restart
  // io.back.adcClockTuning.input.mode := adcClockTuning_mode
  // io.back.adcClockTuning.input.duration := adcClockTuning_duration
  // io.back.adcClockTuning.input.k_p := adcClockTuning_k_p_fixed.asSInt
  // io.back.adcClockTuning.input.k_i := adcClockTuning_k_i_fixed.asSInt
  // io.back.adcClockTuning.input.p_control_only := adcClockTuning_p_control_only
  // io.back.adcClockTuning.input.nominal_adc_clock_freq := adcClockTuning_nominal_adc_clock_freq


  io.back.messages.rxErrorMessage <> rxErrorMessage
  io.back.messages.rxFinishMessage <> rxFinishMessage
  io.back.messages.txErrorMessage <> txErrorMessage

  // io.tuning.i.vga_gain_ctrl := i_vga_gain_ctrl
  io.tuningControl.i.AGC.useAGC := i_vgaAtten_useAGC
  io.tuningControl.i.AGC.control.reset := i_vgaAtten_reset
  io.tuningControl.i.AGC.control.sampleWindow := i_vgaAtten_sampleWindow
  io.tuningControl.i.AGC.control.idealPeakToPeak := i_vgaAtten_idealPeakToPeak
  io.tuningControl.i.AGC.control.toleranceP2P := i_vgaAtten_toleranceP2P
  io.tuningControl.i.AGC.control.gainInc := i_vgaAtten_gainInc
  io.tuningControl.i.AGC.control.gainDec := i_vgaAtten_gainDec


  io.tuningControl.i.AGC.control.sop := agc_control_sop
  io.tuningControl.i.AGC.control.eop := agc_control_eop

  // io.back.lo_counter := lo_counter




  io.tuningControl.i.DCO.useDCO := i_DCO_useDCO
  io.tuningControl.i.DCO.control.reset := i_DCO_reset
  io.tuningControl.i.DCO.control.gain := Cat(0.U(1.W), i_DCO_gain).asFixedPoint(2.BP)


  // io.tuningControl.debug.enabled := trim_g7(0)
  io.tuningControl.debug.enabled := debug_enable


  // ADC DEBUG WIRE
  // val adc_debug = Wire(io.analog.i(params.adcBits.W)

  // io.tuning.current_dac.i.vga_s2 := i_current_dac_vga_s2
 

 // io.tuning.current_dac.vco := current_dac_vco

  // io.tuning.adc_clk_tuning := Cat(io.back.adcClockTuning.output.control_word, 0.U(1.W))


  // io.tuning.mux.dbg.in := mux_dbg_in
  // io.tuning.mux.dbg.out := mux_dbg_out

  // Enable signals (again, these default to low unless otherwise driven high over MMIO)
//   io.tuning.enable.i.mix :=     enable_i_mix
//   io.tuning.enable.i.buf :=     enable_i_buf
//   io.tuning.enable.i.vga :=     enable_i_vga
//  // io.tuning.enable.i.bpf :=     enable_i_bpf


//   io.tuning.enable.rx1 :=    enable_rx1
//   io.tuning.enable.rx2 :=    enable_rx2
//   io.tuning.enable.vco_lo :=    enable_vco_lo
//   io.tuning.enable.ext_lo :=    enable_ext_lo
//   io.tuning.enable.pa :=    enable_pa
  io.tuning.enable.rx.aabuf  := enable_rx_aabuf
  io.tuning.enable.rx.aadiv  := enable_rx_aadiv
  io.tuning.enable.rx.adc    := enable_rx_adc
  io.tuning.enable.rx.bbck   := enable_rx_bbck
  io.tuning.enable.rx.lobuf  := enable_rx_lobuf
  io.tuning.enable.rx.mxdiv2 := enable_rx_mxdiv2
  io.tuning.enable.rx.vga    := enable_rx_vga


  io.tuning.enable.tx.div2   := enable_tx_div2
  io.tuning.enable.tx.lobuf  := enable_tx_lobuf
  io.tuning.enable.tx.pa     := enable_tx_pa

  io.tuning.enable.vco.en    := enable_vco_en
  io.tuning.enable.vco.enmod := enable_vco_enmod
  // don't think i need this anymore
  // io.tuningControl.tx.ivco := tx_vco_ivco
  // io.tuningControl.tx.filt := tx_vco_filt 
  // ADD THIS GUY
  // io.tuning.enable.tstmux    := enable_tstmux
  io.tuning.tstmux.en         := tstmux_en
  io.tuning.tstmux.bufmode    := tstmux_bufmode
  io.tuning.tstmux.sigsel     := tstmux_sigsel


 // io.tuning.pwr_tuning := pwr_tuning

 // io.tuning.adc.i.mux_ctrl := i_mux_ctrl

// DEFAULT
     // io.intra.tuning := 0.U.asTypeOf(chiselTypeOf(io.intra.tuning))
  // Explicitly initialize missing RX tuning outputs
  // io.tuning.rx.vga_s2  := 0.U
 // io.tuning.rx.vga_s2 := i_current_dac_vga_s2
  io.tuning.vco.ivco := tx_vco_ivco
  io.tuning.vco.filt := tx_vco_filt
 
  io.tuning.rx.aa_is1  := rx_aa_is1
  io.tuning.rx.aa_is2  := rx_aa_is2
  io.tuning.rx.aafs    := rx_aafs
  io.tuning.rx.aag     := rx_aag
  io.tuning.rx.adcdel  := rx_adcdel
  io.tuning.rx.adcicmp := rx_adcicmp
  io.tuning.rx.adcpw   := rx_adcpw
  io.tuning.rx.gmx     := rx_gmx
  io.tuning.tx.po      := tx_po

  io.tuning.test.ctrl    := test_ctrl
  // io.tuning.tstmux.ctrl := test_ctrl
  // io.tuning.test.bufmode := test_bufmode
  // io.tuning.test.en      := test_en
  // io.tuning.test.sigsel  := test_sigsel



  // Interrupts
  outer.interrupts(0) := io.back.interrupt.rxError
  outer.interrupts(1) := io.back.interrupt.rxStart
  outer.interrupts(2) := io.back.interrupt.rxFinish
  outer.interrupts(3) := io.back.interrupt.txError
  outer.interrupts(4) := io.back.interrupt.txFinish
  outer.interrupts(5) := io.back.ifCounter.output.thresholdInterrupt

  // val lo_counter_decoupled = Wire(new DecoupledIO(UInt(32.W)))
  // val lo_start_debug_decoupled = Wire(new DecoupledIO(UInt(32.W)))
  // val lo_stop_debug_decoupled = Wire(new DecoupledIO(UInt(32.W)))

  // lo_counter_decoupled.bits := io.back.status.status4(31, 0)
  // lo_start_debug_decoupled.bits := io.back.adcClockTuning.output.lo_start_debug(31, 0)
  // lo_stop_debug_decoupled.bits := io.back.adcClockTuning.output.lo_stop_debug(31, 0)
  // lo_counter_decoupled.valid := true.B
  // lo_start_debug_decoupled.valid := true.B
  // lo_stop_debug_decoupled.valid := true.B

  // val lo_counter_buffer = RegInit(0.U(64.W))
  // val lo_start_debug_buffer = RegInit(0.U(64.W))
  // val lo_stop_debug_buffer = RegInit(0.U(64.W))

  // if (lo_counter_decoupled.ready == true.B) {
  //   lo_counter_buffer := io.back.status.status4
  // }

  // if (lo_start_debug_decoupled.ready == true.B) {
  //   lo_start_debug_buffer := io.back.adcClockTuning.output.lo_start_debug
  // }

  // if (lo_stop_debug_decoupled.ready == true.B) {
  //   lo_stop_debug_buffer := io.back.adcClockTuning.output.lo_stop_debug
  // }

  outer.tlRegmap(
    0x00 -> Seq(RegField.w(32, inst)), // Command start
    0x04 -> Seq(RegField.w(32, additionalData)),
    0x08 -> Seq(RegField.r(32, io.back.status.status0)), 
    0x0C -> Seq(RegField.r(32, io.back.status.status1)),
    0x10 -> Seq(RegField.r(32, io.back.status.status2)),
    0x14 -> Seq(RegField.r(32, io.back.status.status3)),
    // 0x18 -> Seq(RegField.r(32, lo_counter_decoupled)),
    // 0x1C -> Seq(RegField.r(32, lo_counter_buffer(63, 32))),

    0x20 -> Seq(
      RegField(1, debug_enable),
      RegField(12, i_vga_gain_ctrl),
      RegField(1, i_vgaAtten_reset),
      RegField(1, i_vgaAtten_useAGC),
      RegField(10, i_vgaAtten_sampleWindow)
    ),
    0x24 -> Seq(
      RegField(10, i_vgaAtten_idealPeakToPeak),
      RegField(10, i_vgaAtten_toleranceP2P),
      RegField(8, i_vgaAtten_gainInc)
    ),
    0x28 -> Seq(
      RegField(8, i_vgaAtten_gainDec),
      RegField(1, i_DCO_useDCO),
      RegField(1, i_DCO_reset),
      RegField(8, i_DCO_gain),
      RegField(6, current_dac_vco)
    ),
    0x2C -> Seq(
      RegField(1, enable_rx_aabuf),
      RegField(1, enable_rx_aadiv),
      RegField(1, enable_rx_adc),
      RegField(1, enable_rx_bbck),
      RegField(1, enable_rx_lobuf),
      RegField(1, enable_rx_mxdiv2),
      RegField(1, enable_rx_vga),
      RegField(1, enable_tx_div2),
      RegField(1, enable_tx_lobuf),
      RegField(1, enable_tx_pa),
      RegField(1, enable_vco_en),
      RegField(1, enable_vco_enmod)
    ),

    0x30 -> Seq(RegField.w(32, lutCmd)),

    0x34 -> Seq(RegField.r(32, rxErrorMessage)), // check interupt rocke thandler

    0x38 -> Seq(RegField.r(32, rxFinishMessage)),
    0x3C -> Seq(RegField.r(32, txErrorMessage)),
    0x40 -> Seq(RegField.w(32, firCmd)),
    0x44 -> Seq(RegField(32, ifCounter_ifTickThreshold)),
        0x48 -> Seq(RegField.r(32, io.back.ifCounter.output.adcTicks)),
    0x4C -> Seq(RegField.r(32, io.back.ifCounter.output.ifTicksPacket)),
    0x50 -> Seq(RegField.r(32, io.back.ifCounter.output.adcTicksPacket)),
    0x54 -> Seq(RegField.r(32, io.back.ifCounter.output.ifTicksPrevPacket)),
    0x58 -> Seq(RegField.r(32, io.back.ifCounter.output.adcTicksPrevPacket)),
    0x5C -> Seq(
      RegField(1, ifCounter_control_restartCounter),
      RegField(1, adcClockCounter_restart), // updated
      RegField(1, adcClockCounter_mode), //updated
      // RegField(1, adcClockTuning_p_control_only),
      RegField(8, adcClockCounter_duration) // updated
    ),

    // ADC Tuning 
    // 0x60 -> Seq(RegField(32, adcClockTuning_k_p)),
    // 0x64 -> Seq(RegField(32, adcClockTuning_k_i)),
    // 0x68 -> Seq(RegField(32, adcClockTuning_nominal_adc_clock_freq)),
    // 0x6C -> Seq(
    //   RegField.r(8, io.back.adcClockTuning.output.control_word),
    //   RegField.r(2, io.back.adcClockTuning.output.sop_eop_debug)
    // ),
    // 0x70 -> Seq(RegField.r(32, io.back.adcClockTuning.output.curr_calc_adc_clock_freq_debug)),
    // 0x74 -> Seq(RegField.r(32, lo_start_debug_decoupled)),
    // 0x78 -> Seq(RegField.r(32, lo_start_debug_buffer(63, 32))),
    // 0x7C -> Seq(RegField.r(32, lo_stop_debug_decoupled)),
    // 0x80 -> Seq(RegField.r(32, lo_stop_debug_buffer(63, 32))),
    // 0x84 -> Seq(RegField.r(32, io.back.adcClockTuning.output.adc_ticks_counter)),
    // 0x88 -> Seq(RegField.r(32, io.back.adcClockTuning.output.f_err.asUInt)),
    // 0x8C -> Seq(RegField.r(32, io.back.adcClockTuning.output.accumulated_err.asUInt)),
    // 0x90 -> Seq(
    //   RegField.r(1, io.back.adcClockTuning.output.controller_active),
    //   RegField.r(1, io.back.adcClockTuning.output.trigger_controller),
    //   RegField.r(10, io.back.adcClockTuning.output.p_term_trunc.asUInt),
    //   RegField.r(10, io.back.adcClockTuning.output.i_term_trunc.asUInt),
    //   RegField.r(1, io.back.adcClockTuning.output.controller_state)
    // ),

    // new mmio registers
    0x94 -> Seq(
      RegField(10, pwr_tuning),
      RegField(2, i_mux_ctrl),
      RegField(3, rx_aa_is1),
      RegField(3, rx_aa_is2),
      RegField(1, rx_aafs),
      RegField(2, rx_aag),
      RegField(3, rx_adcdel)
    ),
    0x98 -> Seq(
      RegField(3, rx_adcicmp),
      RegField(3, rx_adcpw),
      RegField(2, rx_gmx),
      RegField(3, tx_po),

      // RegField(1, test_bufmode),
      // RegField(1, test_en),
      // RegField(4, test_sigsel),

      RegField(1, tstmux_en), //updated
      RegField(1, tstmux_bufmode), //updated
      RegField(4, tstmux_sigsel), //updated
      RegField(4, tx_vco_ivco),
      RegField(1, tx_vco_filt)
    ),

    0x9C -> Seq(RegField(32, test_ctrl)),
    // more adc clock counter inputs
    0xA0 -> Seq(RegField.r(32, adc_clock_ticks)),
    // should be 64.W
    0xB0 -> Seq(RegField.r(64, io.back.lo_counter)),
    // ADC DEBUG
    // 0xC0 -> Seq(RegField.r(3, adc_sel)),
    0xC0 -> Seq(RegField.r(64, adc_bits))

  )
}

// class BasebandModemFrontend(params: BasebandModemParams, beatBytes: Int)(implicit p: Parameters)
//   extends TLRegisterRouter(
//     params.address, "baseband", Seq("ucbbar, riscv"),
//     beatBytes = beatBytes, interrupts = 6)( // TODO: Interrupts and compatible list
//       new TLRegBundle(params, _) with BasebandModemFrontendBundle)(
//       new TLRegModule(params, _, _) with BasebandModemFrontendModule)

class BasebandModem(params: BasebandModemParams, beatBytes: Int)(implicit p: Parameters) extends ClockSinkDomain(ClockSinkParameters())(p) {
  val dma = LazyModule(new EE290CDMA(beatBytes, params.maxReadSize, "baseband"))

  val mmio = TLIdentityNode()
  val mem = dma.id_node

  val basebandFrontend = LazyModule(new BasebandModemFrontend(params, beatBytes))
  val intnode = basebandFrontend.intXing(NoCrossing)

  basebandFrontend.node := mmio

  override lazy val module = new ModemImpl
  class ModemImpl extends Impl with HasBasebandModemAnalogIO {
    val io = dontTouch(IO(new BasebandModemAnalogIO(params)))
    withClockAndReset(clock, reset) {

      // LO/8 Counter
      // val lo_counter = withNewClock(io.tuning.trim.g1(0).asClock) {
      // val lo_counter = withNewClock(io.intra.lo_div8_clock.asClock) {
      // val lo_counter = withNewClock(io.intra.lo_div8_clock.asClock) {
      
      val lo_counter = withNewClock(io.intra.lo_div32_clock.asClock) {

        val ctr = Reg(UInt(64.W))
        ctr := ctr + 1.U
        ctr
      }
      // force elaboration
      // dontTouch(io.intra.data.tx.vco.cap_fine)

      // Incoming Command Queue
      val cmdQueue = Queue(basebandFrontend.module.io.back.cmd, params.cmdQueueDepth)

      // Baseband Modem and Controller
      val bmc = Module(new BMC(params, beatBytes))
      bmc.clock := clock
      bmc.io.analog.data.rx <> io.intra.data.rx

      // bmc.io.analog.data.tuning <> io.intra.data.tuning
     // bmc.io.lo_div8_clock := io.intra.lo_div8_clock
      bmc.io.lo_div32_clock := io.intra.lo_div32_clock

      // bmc.io.div32_clock := io.intra.data.tx.vco.div32
      bmc.io.lo_counter := lo_counter
      bmc.io.cmd <> cmdQueue
      bmc.io.dma.readReq <> dma.module.io.read.req
      bmc.io.dma.readResp <> dma.module.io.read.resp
      bmc.io.dma.readData <> dma.module.io.read.queue
      bmc.io.dma.writeReq <> dma.module.io.write.req
      bmc.io.lutCmd <> basebandFrontend.module.io.back.lutCmd
      bmc.io.firCmd <> basebandFrontend.module.io.back.firCmd
      bmc.io.ifCounter <> basebandFrontend.module.io.back.ifCounter

     // bmc.io.adcClockTuning <> basebandFrontend.module.io.back.adcClockTuning
      bmc.io.adcClockCounter <> basebandFrontend.module.io.back.adcClockCounter
      // bmc.io.lo_counter := lo_counter
      bmc.io.tuning <> basebandFrontend.module.io.tuningControl



      // bmc.io.analog.data.tx.vco.div32 := io.intra.data.tx.vco.div32

      // Interrupt Message Store
      val messageStore = Module(new MessageStore(params))
      messageStore.io.in <> bmc.io.messages
      messageStore.clock := clock
      basebandFrontend.module.io.back.messages <> messageStore.io.out

      // Interrupts
      basebandFrontend.module.io.back.interrupt.rxError  := bmc.io.interrupt.rxError
      basebandFrontend.module.io.back.interrupt.rxStart  := bmc.io.interrupt.rxStart
      basebandFrontend.module.io.back.interrupt.rxFinish := bmc.io.interrupt.rxFinish
      basebandFrontend.module.io.back.interrupt.txError  := bmc.io.interrupt.txError
      basebandFrontend.module.io.back.interrupt.txFinish := bmc.io.interrupt.txFinish
      basebandFrontend.module.io.back.lo_counter := lo_counter

      // Status
      basebandFrontend.module.io.back.status.status0 := Cat(io.intra.data.rx.i.data,
                                                    bmc.io.state.mainControllerState,
                                                    bmc.io.state.txControllerState,
                                                    bmc.io.state.rxControllerState,
                                                    bmc.io.state.txState,
                                                    bmc.io.state.disassemblerState,
                                                    bmc.io.state.assemblerState)
      basebandFrontend.module.io.back.status.status1 := Cat(io.intra.data.rx.i.valid,
                                                    bmc.io.state.i.dcoIndex,
                                                    bmc.io.state.i.agcIndex,
                                                    bmc.io.state.modIndex)
      basebandFrontend.module.io.back.status.status2 := bmc.io.state.bleBitCount
      basebandFrontend.module.io.back.status.status3 := bmc.io.state.lrwpanBitCount
      basebandFrontend.module.io.back.status.status4 := lo_counter

      // Other off chip / analog IO
     // io.intra.tuning.trim <> basebandFrontend.module.io.tuning.trim
     // io.intra.tuning.i.bpf := basebandFrontend.module.io.tuning.i.bpf

      // Current DAC for the VGAs, optionally controlled by the DCOC circuit

      // io.intra.tuning.rx.vga_s2 := Mux(basebandFrontend.module.io.tuningControl.i.DCO.useDCO,
      //   bmc.io.analog.data.tuning.rx.vga_s2,
      //   basebandFrontend.module.io.tuning.rx.vga_s2
      // )
      // io.intra.tuning.current_dac.q.vga_s2 := Mux(basebandFrontend.module.io.tuningControl.q.DCO.useDCO,
      //   bmc.io.analog.data.tuning.q.vga_s2,
      //   basebandFrontend.module.io.tuning.current_dac.q.vga_s2
      // )
      val useAGC = basebandFrontend.module.io.tuningControl.i.AGC.useAGC
      // VGA gain control, optionally controlled by the AGC circuit
      io.intra.tuning.rx.vga1g := Mux(useAGC,

        bmc.io.dataTuning.rx.vga1g,             // From AGC/LUT

        basebandFrontend.module.io.tuning.rx.vga1g      // From Manual Register
      )
      
      io.intra.tuning.rx.vga2g := Mux(useAGC,

        bmc.io.dataTuning.rx.vga2g,

        basebandFrontend.module.io.tuning.rx.vga2g
      )
      
      io.intra.tuning.rx.vga3g := Mux(useAGC,

        bmc.io.dataTuning.rx.vga3g,

        basebandFrontend.module.io.tuning.rx.vga3g
      )
      
      // io.intra.tuning.i.vga_gain_ctrl := Mux(basebandFrontend.module.io.tuningControl.i.AGC.useAGC,
      //   bmc.io.analog.data.tuning.i.vgaAtten,
      //   basebandFrontend.module.io.tuning.i.vga_gain_ctrl
      // )
      // io.intra.tuning.q.vga_gain_ctrl := Mux(basebandFrontend.module.io.tuningControl.q.AGC.useAGC,
      //   bmc.io.analog.data.tuning.q.vgaAtten,
      //   basebandFrontend.module.io.tuning.q.vga_gain_ctrl
      // )

      // Enable bits to the analog RF circuits
    //   io.intra.tuning.enable.i := Mux(basebandFrontend.module.io.tuningControl.debug.enabled,
    //     basebandFrontend.module.io.tuning.enable.i,
    //     bmc.io.analog.enable.rx
    //   )

    // io.intra.tuning.enable.vco_lo := basebandFrontend.module.io.tuning.enable.vco_lo
    //   io.intra.tuning.enable.rx1 := basebandFrontend.module.io.tuning.enable.rx1
    //   io.intra.tuning.enable.rx2 := basebandFrontend.module.io.tuning.enable.rx2
    //   io.intra.tuning.enable.vco_lo := basebandFrontend.module.io.tuning.enable.vco_lo
    //   io.intra.tuning.enable.ext_lo := basebandFrontend.module.io.tuning.enable.ext_lo
    //   io.intra.tuning.enable.pa := basebandFrontend.module.io.tuning.enable.pa
    val debug_mode = basebandFrontend.module.io.tuningControl.debug.enabled

      io.intra.tuning.enable.rx := Mux(debug_mode,
        basebandFrontend.module.io.tuning.enable.rx,
        bmc.io.analog.enable.rx
      )

      io.intra.tuning.enable.tx := Mux(debug_mode,
        basebandFrontend.module.io.tuning.enable.tx,
        bmc.io.analog.enable.tx
      )

      io.intra.tuning.enable.vco := Mux(debug_mode,
        basebandFrontend.module.io.tuning.enable.vco,
        bmc.io.analog.enable.vco
      )


   // io.intra.tuning.enable.tstmux := basebandFrontend.module.io.tuning.enable.tstmux
    
    // io.intra.tuning.mux := basebandFrontend.module.io.tuning.mux
     // io.intra.tuning.current_dac.vco := basebandFrontend.module.io.tuning.current_dac.vco
     //  io.intra.tuning.adc_clk_tuning := basebandFrontend.module.io.tuning.adc_clk_tuning
     // io.intra.tuning.pwr_tuning := basebandFrontend.module.io.tuning.pwr_tuning
      // io.intra.tuning.adc.i.mux_ctrl := basebandFrontend.module.io.tuning.adc.i.mux_ctrl
      // io.intra.tuning.adc.q.mux_ctrl := basebandFrontend.module.io.tuning.adc.q.mux_ctrl
      // Explicitly wire missing VCO data signals from bmc to intra
      io.intra.data.tx.vco.cap_fine := bmc.io.analog.data.tx.vco.cap_fine
      // io.intra.data.tx.vco.ivco     := bmc.io.analog.data.tx.vco.ivco
      // io.intra.data.tx.vco.filt     := bmc.io.analog.data.tx.vco.filt

      io.intra.tuning.vco.ivco := basebandFrontend.module.io.tuning.vco.ivco
      io.intra.tuning.vco.filt := basebandFrontend.module.io.tuning.vco.filt

      // Explicitly wire missing RX tuning signals from frontend to intra
     // io.intra.tuning.rx.vga_s2  := basebandFrontend.module.io.tuning.rx.vga_s2
      io.intra.tuning.rx.aa_is1  := basebandFrontend.module.io.tuning.rx.aa_is1
      io.intra.tuning.rx.aa_is2  := basebandFrontend.module.io.tuning.rx.aa_is2
      io.intra.tuning.rx.aafs    := basebandFrontend.module.io.tuning.rx.aafs
      io.intra.tuning.rx.aag     := basebandFrontend.module.io.tuning.rx.aag
      io.intra.tuning.rx.adcdel  := basebandFrontend.module.io.tuning.rx.adcdel
      io.intra.tuning.rx.adcicmp := basebandFrontend.module.io.tuning.rx.adcicmp
      io.intra.tuning.rx.adcpw   := basebandFrontend.module.io.tuning.rx.adcpw
      
      // dontTouch(io.intra.tuning.rx.aa_is1)
      // dontTouch(io.intra.tuning.rx.aa_is2)
      // dontTouch(io.intra.tuning.rx.aafs)
      // dontTouch(io.intra.tuning.rx.aag)


      io.intra.tuning.rx.gmx := basebandFrontend.module.io.tuning.rx.gmx
      io.intra.tuning.tx.po := basebandFrontend.module.io.tuning.tx.po
      // TEST WHERE DO THESE GO???
      io.intra.tuning.test.ctrl := basebandFrontend.module.io.tuning.test.ctrl

      // io.intra.tuning.test.bufmode := basebandFrontend.module.io.tuning.test.bufmode
      // io.intra.tuning.test.en := basebandFrontend.module.io.tuning.test.en
      // io.intra.tuning.test.sigsel := basebandFrontend.module.io.tuning.test.sigsel
      io.intra.tuning.tstmux.bufmode := basebandFrontend.module.io.tuning.tstmux.bufmode //changed
      io.intra.tuning.tstmux.en := basebandFrontend.module.io.tuning.tstmux.en //changed
      io.intra.tuning.tstmux.sigsel := basebandFrontend.module.io.tuning.tstmux.sigsel //changed


      // The log cut off here, but if rx.gmx, tx.po, or test.* throw similar 
      // errors in this module, route them exactly like the lines above.
      // io.intra.data.tx.vco.cap_fine := bmc.io.analog.data.tx.vco.cap_fine
      io.intra.data.tx.vco.cap_mod := bmc.io.analog.data.tx.vco.cap_mod
      io.intra.data.tx.vco.cap_medium := bmc.io.analog.data.tx.vco.cap_medium
      io.intra.data.tx.vco.cap_coarse := bmc.io.analog.data.tx.vco.cap_coarse


      // io.intra.tuning.adc_debug.adc_bits := basebandFrontend.module.io.tuning.adc_debug.adc_bits
      // io.intra.tuning.adc_debug.adc_sel := basebandFrontend.module.io.tuning.adc_debug.adc_sel
      basebandFrontend.module.io.back.adc_debug <> bmc.io.adc_debug
    
   //   io.intra.data.tx.vco.freq_reset := bmc.io.analog.data.tx.vco.freq_reset

      io.bump.offChipMode.rx := bmc.io.analog.offChipMode.rx
      io.bump.offChipMode.tx := bmc.io.analog.offChipMode.tx
    }
  }
}

