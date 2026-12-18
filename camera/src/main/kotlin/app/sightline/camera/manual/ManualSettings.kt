package app.sightline.camera.manual

/**
 * One requested manual exposure state, in the units the UI thinks in.
 *
 * Every field is nullable and null means "not requested", which is not the same as zero. That
 * distinction carries real meaning for each control: a null [iso] leaves sensitivity under auto
 * exposure, while `iso = 0` would be a sensitivity no sensor has; a null [focusDioptres] leaves
 * autofocus running, while `0.0` dioptres is a real request for infinity focus. The class therefore
 * never fills a null in with a default, and [clampedTo] preserves nulls rather than clamping them to
 * the nearest bound.
 *
 * Deliberately pure Kotlin, with no `android.*` import, because this is the object the whole manual
 * feature is tested through: [clampedTo] is where device ranges from real probe data are applied,
 * and it must be provable without a phone.
 *
 * Units, since two of them are easy to get wrong:
 *  - [iso] is ISO arithmetic sensitivity, matching `SENSOR_SENSITIVITY`.
 *  - [shutterNanos] is an exposure time in nanoseconds, matching `SENSOR_EXPOSURE_TIME`.
 *  - [exposureCompensation] is in [EV_STEPS_PER_EV]-ths of a stop (thirds), counted from zero
 *    compensation. It is deliberately not camera2's raw compensation index: that index is only
 *    meaningful together with `CONTROL_AE_COMPENSATION_STEP`, so a device with a 1/2 EV step and a
 *    device with a 1/3 EV step would disagree about what "-3" means. Thirds are one unit every
 *    device can be converted into, and the bridge does that conversion. -6 is therefore -2.0 EV.
 *  - [focusDioptres] is focus distance in DIOPTRES, which is 1/metres and therefore inverted from
 *    intuition: 0 means infinity, 1.0 means one metre, 2.0 means half a metre, and a larger number
 *    is CLOSER, not further. The largest value a lens can take is its
 *    `LENS_INFO_MINIMUM_FOCUS_DISTANCE`, which is the closest it can focus.
 */
data class ManualSettings(
    val iso: Int? = null,
    val shutterNanos: Long? = null,
    val exposureCompensation: Int? = null,
    val focusDioptres: Float? = null,
) {

    /**
     * True when this state asks for manual exposure, i.e. when either [iso] or [shutterNanos] is
     * set.
     *
     * Derived rather than stored so it can never disagree with the fields. It is true when EITHER
     * is set, not both, because setting only one of them still requires `CONTROL_AE_MODE_OFF`: AE off
     * is what stops the HAL recomputing that one value on the next frame. A state with only
     * [exposureCompensation] or only [focusDioptres] set is NOT manual here, since compensation rides
     * on the auto-exposure loop and focus is a separate actuator, so neither needs AE switched off.
     * That is exactly why [exposureCompensation] is meaningless once this is true, and the bridge
     * drops it in that case.
     *
     * One consequence to be aware of: with AE off and only one of the two exposure values provided,
     * the other one does NOT float. It falls back to whatever default the HAL uses for an absent
     * `SENSOR_EXPOSURE_TIME` or `SENSOR_SENSITIVITY`, which is rarely the exposure anyone wanted.
     * The bridge deliberately does not invent the missing value (any choice would be a guess about
     * the picture), so a UI that lets the user fix the ISO should also send a shutter speed.
     */
    val isManual: Boolean
        get() = iso != null || shutterNanos != null

    /**
     * Returns a copy with every non-null value pulled inside its device range.
     *
     * Nulls stay null (see the class note), and a value whose range is unsupported becomes null
     * rather than being clamped to a bound of a range the device does not really have. This is the
     * single place where real probe data is enforced, so a caller cannot accidentally send ISO 50 to
     * a realme RMX3461 (ISO 100-1600) or a 32 s exposure to a vivo I2203 (78 us - 10.5 s).
     *
     * Note that clamping is not gating: this method will happily clamp into a range that the caller
     * should not have offered at all. Gating on `CameraCapabilities.canSetIso` and friends still has
     * to happen before a control is shown; clamping only guarantees that whatever is sent is
     * in-bounds.
     */
    fun clampedTo(
        isoRange: ManualRange,
        shutterRange: ManualRange,
        evRange: ManualRange,
        focusRange: ManualRange,
    ): ManualSettings = copy(
        iso = isoRange.clampIntOrNull(iso),
        shutterNanos = shutterRange.clampNanosOrNull(shutterNanos),
        exposureCompensation = evRange.clampIntOrNull(exposureCompensation),
        focusDioptres = focusRange.clampOrNull(focusDioptres),
    )

    companion object {
        /**
         * How many [exposureCompensation] steps make one stop.
         *
         * Three, because 1/3 EV is the finest compensation step phones report (1/2 EV exists but is
         * coarser, so it can always be reached from thirds by rounding). Using a fixed unit here
         * keeps [ManualSettings] device-independent; the conversion to a device's own index lives in
         * the bridge.
         */
        const val EV_STEPS_PER_EV: Int = 3

        /** Nothing requested: the state that means "let the camera decide". */
        val AUTO: ManualSettings = ManualSettings()
    }
}
