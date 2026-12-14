package data.project.draft

import data.project.Car
import data.project.CurrentProject
import data.project.Revision
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.File
import java.time.LocalDate

/**
 * The draft workflow's binding to the app's project store ([CurrentProject] and the [data.project.ProjectStore]
 * it holds). Every call reads the store that is current now, so a store swapped in by
 * [CurrentProject.useStore] is followed without rebinding.
 */
object StoreDraftProjects : DraftProjects {

    /** [CurrentProject.car] seen as a [DraftCar]; always read through, never cached. */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val currentCar: StateFlow<DraftCar?> = object : StateFlow<DraftCar?> {
        override val value: DraftCar? get() = CurrentProject.car.value?.let(::draftCar)
        override val replayCache: List<DraftCar?> get() = listOf(value)
        override suspend fun collect(collector: FlowCollector<DraftCar?>): Nothing {
            CurrentProject.car.map { it?.let(::draftCar) }.distinctUntilChanged().collect(collector)
            awaitCancellation()
        }
    }

    /** Fires when the open car's revisions (numbers, names, parents, flags), active revision, or definitions change. */
    override val changes: Flow<Unit> =
        CurrentProject.car.map { Triple(it?.id, it?.revisions, it?.activeRevision to it?.definitions) }.distinctUntilChanged().map { }

    private fun draftCar(car: Car) = DraftCar(car.id, CurrentProject.store.value.carDir(car.id))

    private fun carOrNull(carId: String): Car? = CurrentProject.store.value.cars.value.firstOrNull { it.id == carId }

    private fun revision(carId: String, r: Revision) =
        DraftRevision(r.number, r.name, r.parent, CurrentProject.store.value.revisionBin(carId, r.number))

    override fun car(carId: String): DraftCar? = carOrNull(carId)?.let(::draftCar)

    override fun revisions(carId: String): List<DraftRevision> =
        carOrNull(carId)?.revisions.orEmpty().map { revision(carId, it) }

    override fun onTheCar(carId: String): Int? = carOrNull(carId)?.revisions?.firstOrNull { it.onTheCar }?.number

    override fun activeRevision(carId: String): Int? = carOrNull(carId)?.activeRevision

    override fun setActiveRevision(carId: String, number: Int?) {
        CurrentProject.store.value.setActiveRevision(carId, number)
    }

    override fun addRevision(carId: String, name: String, parent: Int, bin: File): DraftRevision {
        val car = carOrNull(carId)
        val activeNorm = car?.definitions?.normalized()
        val activeDefId = if (car != null && activeNorm != null && activeNorm.hasDefinitionSource) {
            car.definitionLibrary.firstOrNull { it.definitions.normalized() == activeNorm }?.id
                ?: car.revisions.firstOrNull { it.number == parent }?.definitionId
        } else {
            car?.revisions?.firstOrNull { it.number == parent }?.definitionId
        }
        val registered = CurrentProject.store.value.importRevision(
            carId = carId, bin = bin, name = name, flashedOn = null, onTheCar = false, parent = parent,
            definitionId = activeDefId,
        )
        return revision(carId, registered)
    }

    override fun markFlashed(carId: String, number: Int, on: LocalDate) {
        val store = CurrentProject.store.value
        store.setFlashedOn(carId, number, on)
        store.setOnTheCar(carId, number)
    }

    override fun setWorkingBin(carId: String, bin: File) {
        CurrentProject.store.value.updateCar(carId) { it.copy(workingBin = bin.absolutePath) }
    }

    override fun definitionIdForRevision(carId: String, revisionNumber: Int): String? =
        carOrNull(carId)?.definitionFor(revisionNumber)?.id

    override fun activeDefinitionId(carId: String): String? {
        val car = carOrNull(carId) ?: return null
        val norm = car.definitions.normalized()
        if (!norm.hasDefinitionSource) return null
        return car.effectiveLibrary().firstOrNull { it.definitions.normalized() == norm }?.id
    }

    override fun applyDefinition(carId: String, definitionId: String?) {
        if (definitionId != null && CurrentProject.car.value?.id == carId) {
            CurrentProject.selectActiveDefinition(definitionId)
        }
    }

    override fun revisionOwning(file: File): Pair<String, DraftRevision>? {
        if (file.path.isEmpty()) return null
        val target = runCatching { file.canonicalFile }.getOrDefault(file.absoluteFile)
        val store = CurrentProject.store.value
        for (car in store.cars.value) for (r in car.revisions) {
            val bin = store.revisionBin(car.id, r.number)
            val same = runCatching { bin.canonicalFile == target }.getOrDefault(false)
            if (same) return car.id to revision(car.id, r)
        }
        return null
    }
}
