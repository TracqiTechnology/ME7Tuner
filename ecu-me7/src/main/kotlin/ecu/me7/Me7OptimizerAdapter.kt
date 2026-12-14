package ecu.me7

import data.model.EcuPlatform
import ecu.shared.StaticVeOptimizerPipeline

/**
 * Optimizer pipeline for Bosch ME7.x (static `KFURL`/`KFPBRK` VE model + ME7 velocity PID).
 */
object Me7OptimizerAdapter : StaticVeOptimizerPipeline(pidPlatform = EcuPlatform.ME7)
