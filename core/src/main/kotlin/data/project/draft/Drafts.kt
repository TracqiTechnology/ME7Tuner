package data.project.draft

import data.preferences.bin.BinFilePreferences
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.time.LocalDate

/**
 * Legacy process-wide facade delegating to a default [DraftService] instance.
 * Retained only while remaining tests migrate off static `Drafts.*` to Koin-injected [DraftService].
 */
object Drafts {
    const val STILL_IN_USE = DraftService.STILL_IN_USE
    const val NO_CAR = DraftService.NO_CAR

    private val service = DraftService(
        initialProjects = StoreDraftProjects,
        openBinFlow = BinFilePreferences.file,
        onPointOpenBin = { _, bin -> BinFilePreferences.setFile(bin) }
    )

    var parentLogs: ParentLogs
        get() = service.parentLogs
        set(value) { service.parentLogs = value }

    fun bind(store: DraftProjects) = service.bind(store)
    fun unbind() = service.bind(StoreDraftProjects)

    val car: StateFlow<DraftCar?> get() = service.car
    val version: StateFlow<Long> get() = service.version
    val state: StateFlow<DraftState> get() = service.state
    val current: StateFlow<Draft?> get() = service.current
    val writeTarget: StateFlow<WriteTarget> get() = service.writeTarget

    fun onTheCar(car: DraftCar): Int? = service.onTheCar(car)
    fun markableRevision(car: DraftCar): DraftRevision? = service.markableRevision(car)
    fun resolveWriteTarget(): WriteTarget = service.resolveWriteTarget()
    fun latest(car: DraftCar): DraftRevision? = service.latest(car)
    fun baseRevision(car: DraftCar): DraftRevision? = service.baseRevision(car)
    fun draftOf(car: DraftCar): Draft? = service.draftOf(car)
    fun stateOf(car: DraftCar): DraftState = service.stateOf(car)
    fun recover(car: DraftCar) = service.recover(car)
    fun create(car: DraftCar, fromParent: Int? = null): Draft = service.create(car, fromParent)
    fun open(car: DraftCar): Draft? = service.open(car)
    fun finish(car: DraftCar, name: String): DraftRevision = service.finish(car, name)
    fun discard(car: DraftCar): Draft? = service.discard(car)
    fun markFlashed(car: DraftCar, number: Int, on: LocalDate = LocalDate.now()) = service.markFlashed(car, number, on)
    fun markFlashed(carId: String, number: Int, on: LocalDate = LocalDate.now()) = service.markFlashed(carId, number, on)
    fun lockedReason(file: File): String? = service.lockedReason(file)
}
