package hd.kinoshka.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.res.ResourcesCompat

/**
 * Full-screen handoff from the system splash to a vector logo.
 *
 * The overlay keeps the K exactly where the system splash drew it and simply
 * fades it out with the black backdrop. No pulse and no zoom: the launch reads
 * as "the icon dissolves", not "the icon flies into the screen".
 *
 * Timeline:
 *  0–50 ms    hold the icon at the system splash position;
 * 50–370 ms   the glyph and the backdrop fade out together.
 */
class SplashLogoOverlayView(context: Context) : View(context) {

    private val logo: Drawable = requireNotNull(
        ResourcesCompat.getDrawable(context.resources, R.drawable.ic_splash_monochrome, context.theme)
    )
    private val base = RectF()
    private var logoAlpha = 1f
    private var backdropAlpha = 1f
    private var animator: ValueAnimator? = null

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        // The splash handoff must not steal input from the already-composed app.
        isEnabled = false
    }

    fun start(startRect: RectF, onFinished: () -> Unit) {
        base.set(startRect)
        logoAlpha = 1f
        backdropAlpha = 1f

        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 370L
            interpolator = LinearInterpolator()
            addUpdateListener { valueAnimator ->
                val t = valueAnimator.animatedValue as Float
                val elapsed = t * 370f
                val fade = ((elapsed - 50f) / 320f).coerceIn(0f, 1f)
                logoAlpha = 1f - fade
                backdropAlpha = 1f - fade
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    onFinished()
                }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (backdropAlpha > 0f) {
            canvas.drawColor(
                Color.argb((backdropAlpha * 255f).toInt().coerceIn(0, 255), 0, 0, 0)
            )
        }
        if (logoAlpha <= 0f) return

        logo.alpha = (logoAlpha * 255f).toInt().coerceIn(0, 255)
        logo.setBounds(
            base.left.toInt(),
            base.top.toInt(),
            base.right.toInt(),
            base.bottom.toInt()
        )
        logo.draw(canvas)
    }
}
