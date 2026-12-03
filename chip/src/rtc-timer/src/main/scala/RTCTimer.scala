package rtc_timer

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.{Parameters, Field, Config}
import freechips.rocketchip.diplomacy._
import freechips.rocketchip.regmapper._
import freechips.rocketchip.subsystem._
import freechips.rocketchip.tilelink._
import freechips.rocketchip.prci._
import freechips.rocketchip.util._
import freechips.rocketchip.interrupts._
import ee290cdma._

case class RTCParams (
  address: BigInt = 0x5000,
  numInterrupts: Int = 6
)

case object RTCTimerKey extends Field[Option[RTCParams]](None)

trait HasRTCIO {
  def io: RTCTopIO
}

class RTCTopIO(params: RTCParams) extends Bundle {
  val rtc_clock = Input(Clock())
}

class RTCMMIO(params: RTCParams) extends Bundle {
  val task_start = Input(Bool())
  val task_clear = Input(Bool())
  val task_trigovrflw = Input(Bool())
  // val interrupt_set = Input(UInt(params.numInterrupts.W))
  val prescaler = Input(UInt(12.W))
  // val cc0 = Input(UInt(32.W))
  // val cc1 = Input(UInt(32.W))
  // val cc2 = Input(UInt(32.W))
  // val cc3 = Input(UInt(32.W))

  val counter = Output(UInt(32.W))
  // val interrupts = Output(UInt(params.numInterrupts.W))
}

class RTCFrontend(params: RTCParams, beatBytes: Int)(implicit p: Parameters) extends ClockSinkDomain(ClockSinkParameters())(p) {
  val mmio = TLIdentityNode()
  val rtcfrontend = LazyModule(new RTCTL(params, beatBytes))
  rtcfrontend.node := mmio
  val intnode = rtcfrontend.intXing(NoCrossing)

  override lazy val module = new RTCImpl(params)
  class RTCImpl(params: RTCParams)(implicit p: Parameters) extends Impl with HasRTCIO {
    val io = dontTouch(IO(new RTCTopIO(params)))
    io <> rtcfrontend.module.io
  }
}

class RTCTL(params_in: RTCParams, beatBytes: Int)(implicit p: Parameters)
  extends RegisterRouter(RegisterRouterParams("scumv-rtc-timer", Seq("ucbbar, riscv"),
      params_in.address, beatBytes= beatBytes))
      with HasTLControlRegMap 
      with HasInterruptSources {
        val params = params_in
        override def nInterrupts = 6
        def tlRegmap(mapping: RegField.Map*): Unit = regmap(mapping:_*)
        override lazy val module = new RTCMMIOImpl(this)
      }

class RTCMMIOImpl(outer: RTCTL) (implicit p: Parameters) extends LazyModuleImp(outer) {
  val params = outer.params
  val io = IO(new RTCTopIO(params))

  val task_start = RegInit(false.B)
  val task_clear = RegInit(false.B)
  val task_trigovrflw = RegInit(false.B)
  val interrupt_set = RegInit(0.U(params.numInterrupts.W))
  val counter = RegInit(0.U(32.W))
  val prescaler = RegInit(0.U(12.W))
  val cc0 = RegInit(0.U(32.W))
  val cc1 = RegInit(0.U(32.W))
  val cc2 = RegInit(0.U(32.W))
  val cc3 = RegInit(0.U(32.W))

  // val interrupts = RegInit(0.U(params.numInterrupts.W))

  // Create a new timer module to run on the RTC Clock
  val timerCounter = Module(new TimerCounter(params))
  timerCounter.clock := io.rtc_clock

  // Synchronize the reset signal to the RTC clock
  val reset_sync = Module(new Synchronizer(numFF = 2))
  reset_sync.io.in := reset
  reset_sync.io.dest_clock := io.rtc_clock
  timerCounter.reset := reset_sync.io.out

  // Async Queue the inputs to the TimerCounter
  val task_start_async = Module(new AsyncQueue[UInt](UInt(1.W), new AsyncQueueParams(depth = 32)))
  task_start_async.io.enq_clock := clock
  task_start_async.io.enq_reset := reset
  task_start_async.io.enq.bits := task_start.asUInt
  task_start_async.io.enq.valid := true.B
  timerCounter.io.task_start := task_start_async.io.deq.bits
  task_start_async.io.deq_clock := io.rtc_clock
  task_start_async.io.deq_reset := reset
  task_start_async.io.deq.ready := true.B

  val task_clear_async = Module(new AsyncQueue[UInt](UInt(1.W), new AsyncQueueParams(depth = 32)))
  task_clear_async.io.enq_clock := clock
  task_clear_async.io.enq_reset := reset
  task_clear_async.io.enq.bits := task_clear.asUInt
  task_clear_async.io.enq.valid := true.B
  timerCounter.io.task_clear := task_clear_async.io.deq.bits
  task_clear_async.io.deq_clock := io.rtc_clock
  task_clear_async.io.deq_reset := reset
  task_clear_async.io.deq.ready := true.B

  val task_trigovrflw_async = Module(new AsyncQueue[UInt](UInt(1.W), new AsyncQueueParams(depth = 32)))
  task_trigovrflw_async.io.enq_clock := clock
  task_trigovrflw_async.io.enq_reset := reset
  task_trigovrflw_async.io.enq.bits := task_trigovrflw.asUInt
  task_trigovrflw_async.io.enq.valid := true.B
  timerCounter.io.task_trigovrflw := task_trigovrflw_async.io.deq.bits
  task_trigovrflw_async.io.deq_clock := io.rtc_clock
  task_trigovrflw_async.io.deq_reset := reset
  task_trigovrflw_async.io.deq.ready := true.B

  val prescaler_async = Module(new AsyncQueue[UInt](UInt(12.W), new AsyncQueueParams(depth = 32)))
  prescaler_async.io.enq_clock := clock
  prescaler_async.io.enq_reset := reset
  prescaler_async.io.enq.bits := prescaler
  prescaler_async.io.enq.valid := !task_start
  timerCounter.io.prescaler := prescaler_async.io.deq.bits
  prescaler_async.io.deq_clock := io.rtc_clock
  prescaler_async.io.deq_reset := reset
  prescaler_async.io.deq.ready := true.B

  // Connect the timer module to the MMIO
  // timerCounter.io.task_start := task_start
  // timerCounter.io.task_clear := task_clear
  // timerCounter.io.task_trigovrflw := task_trigovrflw
  // timerCounter.io.interrupt_set := interrupt_set
  // timerCounter.io.cc0 := cc0
  // timerCounter.io.cc1 := cc1
  // timerCounter.io.cc2 := cc2
  // timerCounter.io.cc3 := cc3
  
  // If counter has started, don't allow the prescaler to be changed
  // when (!task_start) {
  //   timerCounter.io.prescaler := prescaler
  // }

  counter := timerCounter.io.counter

  // Connect the interrupts
  val tick_interrupt_reg = RegInit(false.B)
  val overflow_interrupt_reg = RegInit(false.B)
  val overflow_inter_prior_trigger = RegInit(false.B)
  val compare0_interrupt_reg = RegInit(false.B)
  val compare0_inter_prior_trigger = RegInit(false.B)
  val compare1_interrupt_reg = RegInit(false.B)
  val compare1_inter_prior_trigger = RegInit(false.B)
  val compare2_interrupt_reg = RegInit(false.B)
  val compare2_inter_prior_trigger = RegInit(false.B)
  val compare3_interrupt_reg = RegInit(false.B)
  val compare3_inter_prior_trigger = RegInit(false.B)

  // Set tick interrupt to  high when the counter is incremented for one cycle and low otherwise
  when (timerCounter.io.counter =/= counter) {
    tick_interrupt_reg := true.B
  } .otherwise {
    tick_interrupt_reg := false.B
  }
  // TODO: This is not the correct way to handle the tick interrupts -- return to this later

  // Set overflow interrupt to high when the counter overflows and low otherwise
  when (counter === "hFFFFFFFF".U && overflow_interrupt_reg === false.B && overflow_inter_prior_trigger === false.B) {
    overflow_interrupt_reg := true.B
    overflow_inter_prior_trigger := true.B
  } .otherwise {
    overflow_interrupt_reg := false.B
    when (counter =/= "hFFFFFFFF".U) {
      overflow_inter_prior_trigger := false.B
    }
  }

  // Set compare interrupts to high when the counter matches the compare register and low otherwise
  when (counter === cc0 && compare0_interrupt_reg === false.B && compare0_inter_prior_trigger === false.B) {
    compare0_interrupt_reg := true.B
    compare0_inter_prior_trigger := true.B
  } .otherwise {
    compare0_interrupt_reg := false.B
    when (counter =/= cc0) {
      compare0_inter_prior_trigger := false.B
    }
  }
  when (counter === cc1 && compare1_interrupt_reg === false.B && compare1_inter_prior_trigger === false.B) {
    compare1_interrupt_reg := true.B
    compare1_inter_prior_trigger := true.B
  } .otherwise {
    compare1_interrupt_reg := false.B
    when (counter =/= cc1) {
      compare1_inter_prior_trigger := false.B
    }
  }
  when (counter === cc2 && compare2_interrupt_reg === false.B && compare2_inter_prior_trigger === false.B) {
    compare2_interrupt_reg := true.B
    compare2_inter_prior_trigger := true.B
  } .otherwise {
    compare2_interrupt_reg := false.B
    when (counter =/= cc2) {
      compare2_inter_prior_trigger := false.B
    }
  }
  when (counter === cc3 && compare3_interrupt_reg === false.B && compare3_inter_prior_trigger === false.B) {
    compare3_interrupt_reg := true.B
    compare3_inter_prior_trigger := true.B
  } .otherwise {
    compare3_interrupt_reg := false.B
    when (counter =/= cc3) {
      compare3_inter_prior_trigger := false.B
    }
  }
  
  // interrupts := timerCounter.io.interrupts
  // Generate interrupt wire
  val interrupt_wire = Wire(UInt(params.numInterrupts.W))
  interrupt_wire := interrupt_set & Cat(tick_interrupt_reg, overflow_interrupt_reg, 
                      compare0_interrupt_reg, compare1_interrupt_reg, 
                      compare2_interrupt_reg, compare3_interrupt_reg
                      )

  // Connect the interrupts
  outer.interrupts(0) := interrupt_wire(0).asBool
  outer.interrupts(1) := interrupt_wire(1).asBool
  outer.interrupts(2) := interrupt_wire(2).asBool
  outer.interrupts(3) := interrupt_wire(3).asBool
  outer.interrupts(4) := interrupt_wire(4).asBool
  outer.interrupts(5) := interrupt_wire(5).asBool
  
  // Implement the register map
  outer.tlRegmap(
    0x00 -> Seq(
      RegField.w(1, task_start, RegFieldDesc("TASKS_START", "Start RTC COUNTER")),
    ),
    0x04 -> Seq(
      RegField.w(1, task_clear, RegFieldDesc("TASKS_CLEAR", "Clear RTC COUNTER")),
    ),
    0x08 -> Seq(
      RegField.w(1, task_trigovrflw, RegFieldDesc("TASKS_TRIGOVRFLW", "Set COUNTER to 0xFFFFF0")),
    ),
    0x0C -> Seq(
      RegField.w(params.numInterrupts, interrupt_set, RegFieldDesc("INTENSET", "Enable interrupt for different events (Tick, overflow, compare[0], compare[1], compare[2], compare[3])")),
    ),
    0x10 -> Seq(
      RegField.r(32, counter, RegFieldDesc("COUNTER", "Current COUNTER value")),
    ),
    0x14 -> Seq(
      RegField.w(12, prescaler, RegFieldDesc("PRESCALER", "12 bit prescaler for COUNTER frequency. Must be written when RTC is stopped")),
    ),
    0x18 -> Seq(
      RegField.w(32, cc0, RegFieldDesc("COMPARE0", "Compare register 0")),
    ),
    0x1C -> Seq(
      RegField.w(32, cc1, RegFieldDesc("COMPARE1", "Compare register 1")),
    ),
    0x20 -> Seq(
      RegField.w(32, cc2, RegFieldDesc("COMPARE2", "Compare register 2")),
    ),
    0x24 -> Seq(
      RegField.w(32, cc3, RegFieldDesc("COMPARE3", "Compare register 3")),
    )
  )
}

class TimerCounter(params: RTCParams) extends Module {
  val io = IO(new RTCMMIO(params))
  // The interrupt wire -- 6 bits for the 6 different interrupts (tick, overflow, compare[0], compare[1], compare[2], compare[3])
  // Create a counter that counts up to 32 bits
  val counter = RegInit(0.U(32.W))
  
  // Output the counter value
  io.counter := counter
  // If the counter is cleared, reset it to 0
  when (io.task_clear) {
    counter := 0.U
  }
   // If the overflow task is triggered, set the counter to 0xFFFFFFFF
  .elsewhen (io.task_trigovrflw) {
    counter := "hFFFFFFFF".asUInt(32.W)
  } // Each clock cycle, increment the counter if the RTC is started
  .elsewhen (io.task_start) {
    // Incorperate the prescaler
    val internal_counter = RegInit(0.U(12.W))
    when (internal_counter === io.prescaler) {
      internal_counter := 0.U
      counter := counter + 1.U
      // interrupt_wire := (interrupt_wire | "h20".asUInt(params.numInterrupts.W)) & io.interrupt_set
    } .otherwise {
      internal_counter := internal_counter + 1.U
    }
  }
  // // If the counter overflows, set the overflow interrupt
  // when (counter === "hFFFFFFFF".U) {
  //   interrupt_wire := (interrupt_wire | "h10".asUInt(params.numInterrupts.W)) & io.interrupt_set
  // }
  // // If the counter matches the compare register, set the compare interrupt
  // when (counter === io.cc0) {
  //   io.interrupts := (io.interrupts | "h08".asUInt(params.numInterrupts.W)) & io.interrupt_set
  // }
  // when (counter === io.cc1) {
  //   io.interrupts := (io.interrupts | "h04".asUInt(params.numInterrupts.W)) & io.interrupt_set
  // }
  // when (counter === io.cc2) {
  //   io.interrupts := (io.interrupts | "h02".asUInt(params.numInterrupts.W)) & io.interrupt_set
  // }
  // when (counter === io.cc3) {
  //   io.interrupts := (io.interrupts | "h01".asUInt(params.numInterrupts.W)) & io.interrupt_set
  // }
  // Output the interrupts
  // io.interrupts := Cat(tick_interrupt_reg, overflow_interrupt_reg, 
  //                       compare0_interrupt_reg, compare1_interrupt_reg, 
  //                       compare2_interrupt_reg, compare3_interrupt_reg
  //                       ) & io.interrupt_set
}