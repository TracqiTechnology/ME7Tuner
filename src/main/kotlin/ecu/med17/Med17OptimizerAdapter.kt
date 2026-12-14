package ecu.med17

import data.contract.Med17LogFileContract
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.SignalChain
import ecu.api.EcuOptimizerAdapter

/**
 * Optimizer adapter for Bosch MED17: 2-checked-link signal chain (`TORQUE`, `BOOST`) with
 * ECU-adapted PLSOL/VE steps and MED17 fueling/PFI/HPFP health analysis.
 */
object Med17OptimizerAdapter : EcuOptimizerAdapter {

    override val supported: Boolean = true
    override val hasStaticVeTab: Boolean = false
    override val checkedLinks: List<SignalChain.LinkId> = listOf(
        SignalChain.LinkId.TORQUE,
        SignalChain.LinkId.BOOST
    )

    override fun analyze(request: EcuOptimizerAdapter.AnalysisRequest): OptimizerCalculator.OptimizerResult {
        return OptimizerCalculator.analyzeMed17(
            values = request.values,
            kfldrlMap = request.kfldrlMap,
            kfldimxMap = request.kfldimxMap,
            kfmiopMap = request.kfmiopMap,
            kfmirlMap = request.kfmirlMap,
            ldrxnTarget = request.ldrxnTarget,
            toleranceMbar = request.toleranceMbar,
            minThrottleAngle = request.minThrottleAngle,
            kfldimxOverheadPercent = request.kfldimxOverheadPercent,
            logSummaries = request.logSummaries,
            kfldrq0Map = request.kfldrq0Map,
            kfldrq1Map = request.kfldrq1Map,
            kfldrq2Map = request.kfldrq2Map,
            fupsrlsValues = request.rawMed17Values?.get(Med17LogFileContract.Header.FUPSRLS_HEADER),
            kfmiopMaxEncodable = request.kfmiopMaxEncodable,
            invertThroughKfldrl = request.invertThroughKfldrl,
            boostControlMode = request.boostControlMode,
            rawMed17Values = request.rawMed17Values
        )
    }
}
