package app.sightline.coach.detect

/**
 * How the camera preview is scaled into the preview view.
 *
 * These are the two policies Android's `PreviewView` exposes as `ScaleType`, restated here so
 * that the coordinate maths stays free of Android types.
 */
enum class PreviewScaleType {

    /**
     * The preview is scaled up until it covers the whole view, so the frame is CROPPED on one
     * axis and part of the sensor image is never visible. A rect near the sensor edge can map
     * outside the view; [FrameMapper] clamps it.
     */
    FILL_CENTER,

    /**
     * The preview is scaled down until it fits inside the view, so the view is LETTERBOXED on
     * one axis and part of the view shows nothing. Content still occupies a centred band of the
     * view, and that band is what [FrameMapper] maps into.
     */
    FIT_CENTER,
}
