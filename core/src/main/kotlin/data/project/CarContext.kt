package data.project

import data.model.EcuPlatform
import ecu.api.EcuModule
import ecu.registry.EcuModules

/**
 * Immutable, car-scoped ECU context passed through the UI tree (`LocalCarContext`) and domain
 * entrypoints so screens and tools never race with global mutable preference singletons when
 * switching cars.
 */
data class CarContext(
    val car: Car?,
    val family: EcuPlatform,
    val module: EcuModule,
    val hack5120: Boolean = false
) {
    val carId: String? get() = car?.id
    val profileName: String? get() = car?.profileName

    companion object {
        fun forCar(car: Car): CarContext {
            val mod = EcuModules.forPlatform(car.family)
            return CarContext(
                car = car,
                family = car.family,
                module = mod,
                hack5120 = mod.workflow.capabilities.has5120Hack && car.hack5120
            )
        }

        fun forPlatform(platform: EcuPlatform, car: Car? = null): CarContext {
            val matchingCar = car?.takeIf { it.family == platform }
            val mod = EcuModules.forPlatform(platform)
            return CarContext(
                car = matchingCar,
                family = platform,
                module = mod,
                hack5120 = mod.workflow.capabilities.has5120Hack && (matchingCar?.hack5120 == true)
            )
        }
    }
}
