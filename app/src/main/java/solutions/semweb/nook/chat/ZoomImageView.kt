package solutions.semweb.nook.chat

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

/** A photo to look at closely: two fingers zoom where they are, one finger moves, a double tap zooms on that point */
class ZoomImageView @JvmOverloads constructor(
    context: Context, attributes: AttributeSet? = null
) : AppCompatImageView(context, attributes) {

    private val zoom = PhotoZoom()
    private var photo: Bitmap? = null

    private val twoFingers = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            zoom.hold(detector.focusX, detector.focusY)
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoom.zoomBy(detector.scaleFactor, detector.focusX, detector.focusY)
            show()
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (zoom.isZoomed) {
                zoom.fitAgain()
            } else {
                zoom.hold(e.x, e.y)
                zoom.zoomBy(PhotoZoom.DOUBLE_TAP_ZOOM, e.x, e.y)
            }
            show()
            return true
        }
    })

    /** The middle of the fingers, and how many they are: with another finger the middle jumps, the photo must not */
    private var lastX = 0f
    private var lastY = 0f
    private var lastFingers = 0

    init {
        scaleType = ScaleType.MATRIX
    }

    fun setPhoto(bitmap: Bitmap) {
        photo = bitmap
        setImageBitmap(bitmap)
        fit()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        fit()
    }

    private fun fit() {
        val bitmap = photo ?: return
        zoom.fit(width, height, bitmap.width, bitmap.height)
        show()
    }

    private fun show() {
        imageMatrix = Matrix().apply {
            setScale(zoom.scale, zoom.scale)
            postTranslate(zoom.x, zoom.y)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        twoFingers.onTouchEvent(event)
        taps.onTouchEvent(event)
        move(event)
        return true
    }

    private fun move(event: MotionEvent) {
        val lifted = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        val fingers = (0 until event.pointerCount).filter { it != lifted }
        val x = fingers.map { event.getX(it) }.average().toFloat()
        val y = fingers.map { event.getY(it) }.average().toFloat()
        // During a zoom the photo already follows the fingers
        if (event.actionMasked == MotionEvent.ACTION_MOVE && fingers.size == lastFingers && !twoFingers.isInProgress) {
            zoom.moveBy(x - lastX, y - lastY)
            show()
        }
        lastX = x
        lastY = y
        lastFingers = fingers.size
    }
}
