package ecu.me7

import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.SignalChain
import ecu.api.EcuOptimizerAdapter

/**
 * Optimizer adapter for Bosch ME7 (and MED9): full 4-link signal chain
 * (`TORQUE -> PLSOL -> BOOST -> VE`) with static `KFURL`/`KFPBRK` VE model.
 */
object Me7OptimizerAdapter : EcuOptimizerAdapter {

    override val supported: Boolean = true
    override val hasStaticVeTab: Boolean = true
    override val checkedLinks: List<SignalChain.LinkId> = listOf(
        SignalChain.LinkId.TORQUE,
        SignalChain.LinkId.PLSOL,
        SignalChain.LinkId.BOOST,
        SignalChain.LinkId.VE
    )

    override fun analyze(request: EcuOptimizerAdapter.AnalysisRequest): OptimizerCalculator.OptimizerResult {
        return OptimizerCalculator.analyze(
            values = request.values,
            kfldrlMap = request.kfldrlMap,
            kfldimxMap = request.kfldimxMap,
            kfpbrkMap = request.kfpbrkMap,
            kfmiopMap = request.kfmiopMap,
            kfmirlMap = request.kfmirlMap,
            ldrxnTarget = request.ldrxnTarget,
            toleranceMbar = request.toleranceMbar,
            minThrottleAngle = request.minThrottleAngle,
            kfldimxOverheadPercent = request.kfldimxOverheadPercent,
            kfurl = request.kfurl,
            kfurlMap = request.kfurlMap,
            logSummaries = request.logSummaries,
            kfldrq0Map = request.kfldrq0Map,
            kfldrq1Map = request.kfldrq1Map,
            kfldrq2Map = request.kfldrq2Map,
            kfmiopMaxEncodable = request.kfmiopMaxEncodable,
            invertThroughKfldrl = request.invertThroughKfldrl,
            boostControlMode = request.boostControlMode
        )
    }
}
