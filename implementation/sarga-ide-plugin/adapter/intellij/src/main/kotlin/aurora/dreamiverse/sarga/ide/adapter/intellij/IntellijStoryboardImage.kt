package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.requirePresentationViewUri
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.util.Disposer
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefJSQuery
import javax.swing.SwingUtilities
import java.net.URI

/** Renders the admitted panel URI at fit scale and applies image-only zoom in JCEF. */
internal class IntellijStoryboardImage(private val browser: JBCefBrowser?) {
    private var keyboard: JBCefJSQuery? = null

    fun bindKeys(action: (String) -> Unit) {
        val surface = browser ?: return
        keyboard = JBCefJSQuery.create(surface).apply {
            addHandler { key ->
                SwingUtilities.invokeLater { action(key) }
                null
            }
            Disposer.register(surface, this)
        }
    }

    fun fit() {
        browser?.cefBrowser?.let { surface ->
            surface.executeJavaScript("window.fitStoryboardImage?.()", surface.url.orEmpty(), 0)
        }
    }

    fun show(uri: URI?) {
        if (uri == null) {
            browser?.loadHTML("<p>No image for this panel.</p>")
            return
        }
        requirePresentationViewUri(uri)
        val source = StringUtil.escapeXmlEntities(uri.toASCIIString())
        browser?.loadHTML(
            """
            <!doctype html><meta charset="utf-8">
            <style>html,body{margin:0;width:100%;height:100%;overflow:hidden;background:transparent}
            img{display:block;width:100%;height:100%;object-fit:contain;touch-action:none}
            img.zoomed{cursor:grab} img.zoomed:active{cursor:grabbing}</style>
            <img id="image" alt="Storyboard panel" src="$source" draggable="false">
            <script>
            const image = document.getElementById("image");
            let scale = 1, x = 0, y = 0, drag;
            function draw() {
                const fit = image.naturalWidth ? Math.min(image.clientWidth / image.naturalWidth, image.clientHeight / image.naturalHeight) : 0;
                const clamp = (point, extent, viewport) => {
                    const limit = Math.max(0, (fit * scale * extent - viewport) / 2);
                    return Math.max(-limit, Math.min(limit, point));
                };
                x = clamp(x, image.naturalWidth, innerWidth);
                y = clamp(y, image.naturalHeight, innerHeight);
                image.style.transform = "translate(" + x + "px," + y + "px) scale(" + scale + ")";
                image.classList.toggle("zoomed", scale > 1);
            }
            window.fitStoryboardImage = () => {
                scale = 1;
                x = y = 0;
                draw();
            };
            image.addEventListener("wheel", event => {
                if (!event.ctrlKey || !event.deltaY) return;
                event.preventDefault();
                const unit = event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? innerHeight : 1;
                const next = Math.max(1, Math.min(4, scale * Math.exp(-event.deltaY * unit * 0.0025)));
                const offsetX = event.clientX - innerWidth / 2;
                const offsetY = event.clientY - innerHeight / 2;
                x = offsetX - (offsetX - x) * next / scale;
                y = offsetY - (offsetY - y) * next / scale;
                scale = next;
                draw();
            }, {passive:false});
            image.addEventListener("load", draw);
            window.addEventListener("resize", draw);
            image.addEventListener("pointerdown", event => {
                if (scale === 1 || event.button !== 0) return;
                drag = {id:event.pointerId, x:event.clientX - x, y:event.clientY - y};
                image.setPointerCapture(event.pointerId);
            });
            image.addEventListener("pointermove", event => {
                if (drag?.id !== event.pointerId) return;
                x = event.clientX - drag.x;
                y = event.clientY - drag.y;
                draw();
            });
            image.addEventListener("lostpointercapture", () => { drag = undefined; });
            document.addEventListener("keydown", event => {
                if (!["ArrowLeft", "ArrowRight", "Escape"].includes(event.key) ||
                    event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return;
                event.preventDefault();
                ${keyboard?.inject("event.key").orEmpty()}
            });
            </script>
            """.trimIndent(),
        )
    }
}
