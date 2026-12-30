package cn.duoshelf.incomingfixture;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.pdf.PdfDocument;
import java.io.IOException;
import java.io.OutputStream;

/** Two pages with different color bands, line counts and visible text. */
final class PdfSample {
    static void write(OutputStream destination) throws IOException {
        PdfDocument pdf = new PdfDocument();
        try {
            for (int n = 1; n <= 2; n++) {
                PdfDocument.Page page = pdf.startPage(new PdfDocument.PageInfo.Builder(432, 576, n).create());
                try {
                    Canvas canvas = page.getCanvas();
                    Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                    canvas.drawColor(0xffffffff);
                    paint.setColor(n == 1 ? 0xff00685d : 0xffa43e15);
                    canvas.drawRect(0, 0, 432, 113, paint);
                    paint.setStrokeWidth(9);
                    for (int j = 0; j < n + 1; j++)
                        canvas.drawLine(32, 262 + j * 30, 400 - j * 56, 262 + j * 30, paint);
                    paint.setTextSize(34);
                    paint.setColor(0xffffffff);
                    canvas.drawText(n == 1 ? "Page one" : "Page two", 32, 71, paint);
                    paint.setColor(0xff183c45);
                    paint.setTextSize(28);
                    canvas.drawText(n == 1 ? "DuoShelf-PDF-428" : "DuoShelf-PDF-629", 32, 196, paint);
                } finally { pdf.finishPage(page); }
            }
            pdf.writeTo(destination);
        } finally { pdf.close(); }
    }
}
