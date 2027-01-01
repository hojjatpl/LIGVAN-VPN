package ir.hojjat.aethervpn;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Brief branded splash (750ms): Night Pass route V (v2.48). */
public class SplashActivity extends Activity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean gone;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Ui.initTheme(this);
        FrameLayout root = new FrameLayout(this);
        root.setLayoutDirection(I18n.dir());
        root.setBackgroundColor(0xFF0B100F); // ink in both themes
        Ui.applyInsets(root);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);

        // Night Pass mark: emerald route V with a break in the
        // right arm, apricot node at the vertex, contour ring.
        android.view.View slit = new android.view.View(this) {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas canvas) {
                float w = getWidth(), h = getHeight();
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setColor(0xFF2A3A36);
                paint.setStrokeWidth(w * 0.025f);
                canvas.drawCircle(w * 0.50f, h * 0.50f, w * 0.34f, paint);
                paint.setColor(0xFF2BD9B4);
                paint.setStrokeWidth(w * 0.095f);
                android.graphics.Path path = new android.graphics.Path();
                path.moveTo(w * 0.28f, h * 0.27f);
                path.lineTo(w * 0.50f, h * 0.78f);
                path.lineTo(w * 0.58f, h * 0.60f);
                canvas.drawPath(path, paint);
                canvas.drawLine(w * 0.65f, h * 0.44f, w * 0.73f, h * 0.27f, paint);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0xFF0B100F);
                canvas.drawCircle(w * 0.50f, h * 0.78f, w * 0.085f, paint);
                paint.setColor(0xFFFFB59E);
                canvas.drawCircle(w * 0.50f, h * 0.78f, w * 0.06f, paint);
            }
        };
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                Ui.dp(this, 132), Ui.dp(this, 132));
        llp.gravity = Gravity.CENTER_HORIZONTAL;
        col.addView(slit, llp);

        TextView name = Ui.text(this, "LIGV\u039BN", 32, 0xFFF2F7F7, true);
        name.setLetterSpacing(0.16f);
        Ui.center(name);
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        np.gravity = Gravity.CENTER_HORIZONTAL;
        np.topMargin = Ui.dp(this, 20);
        col.addView(name, np);

        TextView sub = Ui.text(this, "امن، سریع، آزاد", 14, 0xFFB9CFC9, false);
        Ui.center(sub);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sp.gravity = Gravity.CENTER_HORIZONTAL;
        sp.topMargin = Ui.dp(this, 6);
        col.addView(sub, sp);

        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        cp.gravity = Gravity.CENTER;
        root.addView(col, cp);
        setContentView(root);
        Ui.fontTree(this, root);

        col.setAlpha(0f);
        col.setScaleX(0.92f);
        col.setScaleY(0.92f);
        col.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(650).start();

        handler.postDelayed(new Runnable() {
            @Override public void run() { goMain(); }
        }, 750);
    }

    private void goMain() {
        if (gone || isFinishing()) return;
        gone = true;
        startActivity(new Intent(this, MainActivity.class));
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
        finish();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
