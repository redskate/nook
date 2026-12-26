package solutions.semweb.nook.chat

/** Where the photo is and how big: only the calculation, without Android */
class PhotoZoom {

    companion object {
        const val MAX_ZOOM = 10f
        const val DOUBLE_TAP_ZOOM = 3f
    }

    private var viewWidth = 0f
    private var viewHeight = 0f
    private var photoWidth = 0f
    private var photoHeight = 0f
    private var fitScale = 1f

    /** Pixels of the screen for one pixel of the photo, and its upper left corner */
    var scale = 1f; private set
    var x = 0f; private set
    var y = 0f; private set

    val isZoomed: Boolean get() = scale > fitScale * 1.01f

    /** The whole photo, in the middle */
    fun fit(viewWidth: Int, viewHeight: Int, photoWidth: Int, photoHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0 || photoWidth <= 0 || photoHeight <= 0) return
        this.viewWidth = viewWidth.toFloat()
        this.viewHeight = viewHeight.toFloat()
        this.photoWidth = photoWidth.toFloat()
        this.photoHeight = photoHeight.toFloat()
        fitScale = minOf(this.viewWidth / photoWidth, this.viewHeight / photoHeight)
        fitAgain()
    }

    fun fitAgain() {
        scale = fitScale
        keepInside()
    }

    /** The point of the photo that the fingers hold, in pixels of the photo */
    private var heldX = 0f
    private var heldY = 0f

    /** Beginning of a zoom: takes the point under the fingers */
    fun hold(focusX: Float, focusY: Float) {
        heldX = ((focusX - x) / scale).coerceIn(0f, photoWidth)
        heldY = ((focusY - y) / scale).coerceIn(0f, photoHeight)
    }

    /** The point taken with hold() remains under the fingers, also when they move */
    fun zoomBy(factor: Float, focusX: Float, focusY: Float) {
        scale = (scale * factor).coerceIn(fitScale, fitScale * MAX_ZOOM)
        x = focusX - heldX * scale
        y = focusY - heldY * scale
        keepInside()
    }

    fun moveBy(dx: Float, dy: Float) {
        x += dx
        y += dy
        keepInside()
    }

    /** No empty space at the edges, as long as the photo is bigger than the screen */
    private fun keepInside() {
        x = inside(x, photoWidth * scale, viewWidth)
        y = inside(y, photoHeight * scale, viewHeight)
    }

    private fun inside(position: Float, size: Float, available: Float): Float =
        if (size <= available) (available - size) / 2 else position.coerceIn(available - size, 0f)
}
