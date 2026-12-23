package ru.dronegcs.ai.yolo

/**
 * VisDrone-DET source taxonomy. Source IDs here are zero-based, matching
 * YOLO training/export class indices; the original VisDrone category IDs are 1..10.
 */
object VisDroneLabels {
    val names = listOf(
        "pedestrian",
        "people",
        "bicycle",
        "car",
        "van",
        "truck",
        "tricycle",
        "awning-tricycle",
        "bus",
        "motor",
    )

    enum class CanonicalClass(val id: Int) {
        PERSON(0),
        LIGHT_VEHICLE(1),
        ROAD_VEHICLE(2),
    }

    private val canonicalBySourceId = listOf(
        CanonicalClass.PERSON,          // pedestrian
        CanonicalClass.PERSON,          // people
        CanonicalClass.LIGHT_VEHICLE,   // bicycle
        CanonicalClass.ROAD_VEHICLE,    // car
        CanonicalClass.ROAD_VEHICLE,    // van
        CanonicalClass.ROAD_VEHICLE,    // truck
        CanonicalClass.LIGHT_VEHICLE,   // tricycle
        CanonicalClass.LIGHT_VEHICLE,   // awning-tricycle
        CanonicalClass.ROAD_VEHICLE,    // bus
        CanonicalClass.LIGHT_VEHICLE,   // motor
    )

    /** Canonical grouping is auxiliary; callers must retain the source class ID. */
    fun canonicalClass(sourceClassId: Int): CanonicalClass =
        canonicalBySourceId.getOrNull(sourceClassId)
            ?: throw IllegalArgumentException("Unknown VisDrone source class ID: $sourceClassId")

    val canonicalGroupIds: List<Int>
        get() = canonicalBySourceId.map(CanonicalClass::id)
}
