package nfc_modem

import chisel3._
import chisel3.{withClock => withNewClock}
import chisel3.util._
import org.chipsalliance.cde.config._
import freechips.rocketchip.prci._
import freechips.rocketchip.diplomacy._
import freechips.rocketchip.regmapper._
import freechips.rocketchip.interrupts._
import freechips.rocketchip.tilelink._
import freechips.rocketchip.util.AsyncQueue
import fixedpoint._
import fixedpoint.{fromIntToBinaryPoint}
import testchipip.tsi._ 
import testchipip.serdes._

import freechips.rocketchip.prci.ClockSinkParameters

case object NFCModemKey extends Field[Option[NFCModemParams]](None)

class NFCModemAnalogIO(val params: NFCModemParams) extends Bundle {
  val intra = new NFCModemIntraIO(params)
  val bump = new NFCModemBumpIO(params)
}

class NFCModemIntraIO(val params: NFCModemParams) extends Bundle {
  // NFC side analog IOs
  val data = new Bundle {
    val fm_in = Input(UInt(1.W))
    val fm_out = Output(UInt(1.W))
  }
  val fm_clock = Input(Clock())
  val tl_clock = Input(Bool())
  val tuning = new NFCTuningIO()
}

class NFCModemBumpIO(val params: NFCModemParams) extends Bundle {
  val nfc_debug_out = Output(Bool()) // Debug bump
}

class NFCTuningIO() extends Bundle {
  val nfc_cap_dac_tuning_out = Output(UInt(4.W))
}

class NFCDebugInternalIO() extends Bundle {
  val sel = Output(UInt(7.W))
}

class NFCCRCIO() extends Bundle {
  val crc_pass = Input(Bool())
  val crc_fail = Input(Bool())
  val crc_val = Input(UInt(16.W))
}

trait HasNFCModemAnalogIO {
  def io: NFCModemAnalogIO
}

// NFCModemFrontendModule is for MMIO tuning bits and control
class NFCModemFrontend(val params: NFCModemParams, beatBytes: Int)(implicit p: Parameters)
    extends RegisterRouter(RegisterRouterParams("nfc_modem", Seq("ucbbar, riscv"), params.address, beatBytes= beatBytes))
    with HasTLControlRegMap{
  def tlRegmap(mapping: RegField.Map*): Unit = regmap(mapping:_*)
  override lazy val module = new NFCModemFrontendModuleImp(this)
}

class NFCModemFrontendModuleImp(outer: NFCModemFrontend) (implicit p: Parameters) extends LazyModuleImp(outer) {

  val params = outer.params
  val io = IO(new Bundle {
      val tuning = new NFCTuningIO
      val debug = new NFCDebugInternalIO
      val crc_status = new NFCCRCIO
    })

  // External tuning MMIO registers
  val nfc_cap_dac_tuning_out = RegInit(7.U(4.W))

  // Internal tuning and select MMIO registers
  val debug_mux_select = RegInit(0.U(7.W))

  io.tuning.nfc_cap_dac_tuning_out := nfc_cap_dac_tuning_out
  io.debug.sel := debug_mux_select

  outer.tlRegmap(
    0x00 -> Seq(RegField(4, nfc_cap_dac_tuning_out)), // 4 bits used, read register for NFC
    0x01 -> Seq(RegField(7, debug_mux_select)), // RX Debug Mux Select
    0x02 -> Seq(RegField.r(1, io.crc_status.crc_pass)),
    0x03 -> Seq(RegField.r(1, io.crc_status.crc_fail)),
    0x04 -> Seq(RegField.r(1, io.crc_status.crc_val))
    )
}


class NFCModem(params: NFCModemParams, beatBytes: Int)(implicit p: Parameters) extends ClockSinkDomain(ClockSinkParameters())(p) {
  val tsi2tl = LazyModule(new nfc_modem.TSIToTileLink())
  val mem = tsi2tl.node
  
  val mmio = TLIdentityNode()
  val NFCFrontend = LazyModule(new NFCModemFrontend(params, beatBytes))
  NFCFrontend.node := mmio

  override lazy val module = new NFCImpl
  class NFCImpl extends Impl with HasNFCModemAnalogIO {
    val io = dontTouch(IO(new NFCModemAnalogIO(params)))

    io.intra.tuning <> NFCFrontend.module.io.tuning

    // Debug wires (since they might switch around)
    val rx_stream0 = Wire(Bool())
    val rx_stream1 = Wire(Bool())
    val rx_stream2 = Wire(Bool())
    val rx_stream3 = Wire(Bool())
    val rx_stream4 = Wire(Bool())
    val tx_stream0 = Wire(Bool())
    val tx_stream1 = Wire(Bool())
    val tx_stream2 = Wire(Bool())

    // +--------------------------------------------------------------------------------------------+
    // |   CDR and Clock Divider
    // +--------------------------------------------------------------------------------------------+

    val cdr_sof = Wire(Bool())
    val rx_clock = Wire(Bool())
    val tx_clock = Wire(Bool())

    val clock_io = withClockAndReset(io.intra.fm_clock, reset) { Module(new CDRClockGen) }
    clock_io.io.in.fm_in := io.intra.data.fm_in
    cdr_sof := clock_io.io.out.cdr_sof
    rx_clock := clock_io.io.out.rx_clock
    tx_clock := clock_io.io.out.tx_clock

    // +--------------------------------------------------------------------------------------------+
    // |   TSI <--> TL and FIFOS
    // +--------------------------------------------------------------------------------------------+

    val reqFifo = Module(new AsyncQueue(UInt(params.asyncQueueWidth.W)))  // NFC → TileLink request FIFO
    reqFifo.io.enq_clock := rx_clock.asClock
    reqFifo.io.enq_reset := reset

    reqFifo.io.deq_clock := io.intra.tl_clock.asClock
    reqFifo.io.deq_reset := reset
    tsi2tl.module.io.tsi.in <> reqFifo.io.deq


    val ackFifo = Module(new AsyncQueue(UInt(params.asyncQueueWidth.W)))  // TileLink → NFC ack FIFO
    ackFifo.io.enq_clock := io.intra.tl_clock.asClock
    ackFifo.io.enq_reset := reset
    ackFifo.io.enq <> tsi2tl.module.io.tsi.out

    ackFifo.io.deq_clock := tx_clock.asClock
    ackFifo.io.deq_reset := reset
    
    // +--------------------------------------------------------------------------------------------+
    // |   TX Chain (423 KHz)
    // +--------------------------------------------------------------------------------------------+

    val txChain = withClockAndReset(tx_clock.asClock, reset){ Module(new TX) }
    txChain.io.fc32_clk := tx_clock
    txChain.io.in.size := tsi2tl.module.io.size
    txChain.io.in.ackFifoIn <> ackFifo.io.deq
    io.intra.data.fm_out := txChain.io.out.fm_out
    // io.bump.nfc_debug_out.debug_tx := txChain.io.out.debug_out.asBool
    tx_stream0 := txChain.io.out.fm_out.asBool
    tx_stream1 := tx_clock.asBool
    tx_stream2 := txChain.io.out.debug_out.asBool // assembler.io.out.data

    // +--------------------------------------------------------------------------------------------+
    // |   RX Chain (105 KHz)
    // +--------------------------------------------------------------------------------------------+
    
    val rxChain = withClockAndReset(rx_clock.asClock, reset) { Module(new RX) }
    rxChain.io.in.fm_in := io.intra.data.fm_in
    rxChain.io.in.cdr_sof := cdr_sof
    reqFifo.io.enq <> rxChain.io.out.reqFifoOut
    clock_io.io.in.eof_flag := rxChain.io.out.eof_out
    NFCFrontend.module.io.crc_status.crc_pass := rxChain.io.out.crc_pass 
    NFCFrontend.module.io.crc_status.crc_fail := rxChain.io.out.crc_fail
    NFCFrontend.module.io.crc_status.crc_val := rxChain.io.out.crc_val

    // io.bump.nfc_debug_out.debug_rx := rxChain.io.out.debug_out.asBool
    rx_stream0 := io.intra.data.fm_in.asBool
    rx_stream1 := rx_clock.asBool
    rx_stream2 := cdr_sof.asBool
    rx_stream3 := rxChain.io.out.eof_out
    rx_stream4 := rxChain.io.out.debug_out.asBool

    // +--------------------------------------------------------------------------------------------+
    // |   RX/TX Debug MUX
    // +--------------------------------------------------------------------------------------------+

    io.bump.nfc_debug_out := MuxLookup[Bool](NFCFrontend.module.io.debug.sel, rx_stream0) (Seq(
      0.U -> rx_stream0,
      1.U -> rx_stream1,
      2.U -> rx_stream2,
      3.U -> rx_stream3,
      4.U -> rx_stream4,
      5.U -> tx_stream0,
      6.U -> tx_stream1,
      7.U -> tx_stream2
    ))
  }
}