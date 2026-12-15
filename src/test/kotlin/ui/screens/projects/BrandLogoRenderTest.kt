package ui.screens.projects

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.jetbrains.skia.EncodedImageFormat
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import support.TestCarFixture
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import ui.theme.TqTheme
import java.io.File

/**
 * Verifies the MxT brand assets (window icon PNG and dark/light SVG wordmarks) load and rasterize
 * cleanly in Compose Desktop on both dark and light surfaces without throwing or rendering blank.
 */
@OptIn(ExperimentalComposeUiApi::class)
class BrandLogoRenderTest {

    @Suppress("DEPRECATION")
    @Test
    fun `app icon and dark and light SVG wordmarks render cleanly in Compose Desktop`() {
        val outDir = File("build/reports/logo-verify").apply { mkdirs() }

        TestCarFixture.unconfined().use { fixture ->
            fun renderAndCheck(fileName: String, width: Int, height: Int, darkTheme: Boolean, content: @androidx.compose.runtime.Composable () -> Unit) {
                val scene = ImageComposeScene(width = width, height = height, density = Density(2f)) {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = darkTheme) {
                            content()
                        }
                    }
                }
                try {
                    val image = scene.render(0L)
                    val data = image.encodeToData(EncodedImageFormat.PNG)
                        ?: error("Failed to encode $fileName")
                    val bytes = data.bytes
                    assertTrue(bytes.size > 1024, "$fileName PNG unexpectedly tiny (${bytes.size} bytes)")
                    File(outDir, fileName).writeBytes(bytes)
                } finally {
                    scene.close()
                }
            }

            renderAndCheck("window-icon.png", 128, 128, darkTheme = true) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Image(painter = painterResource("icons/icon.png"), contentDescription = "MxT Icon", modifier = Modifier.fillMaxSize())
                }
            }

            renderAndCheck("banner-dark.png", 840, 200, darkTheme = true) {
                val res = if (TqTheme.colors.isDark) "brand/mxt-wordmark.svg" else "brand/mxt-wordmark-light.svg"
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.Center) {
                    Image(painter = painterResource(res), contentDescription = "MxT", modifier = Modifier.height(52.dp))
                }
            }

            renderAndCheck("banner-light.png", 840, 200, darkTheme = false) {
                val res = if (TqTheme.colors.isDark) "brand/mxt-wordmark.svg" else "brand/mxt-wordmark-light.svg"
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.Center) {
                    Image(painter = painterResource(res), contentDescription = "MxT", modifier = Modifier.height(52.dp))
                }
            }

            renderAndCheck("choose-customer-dark.png", 1200, 720, darkTheme = true) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    ChooseCustomerScreen(NavigationState())
                }
            }

            renderAndCheck("choose-customer-light.png", 1200, 720, darkTheme = false) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    ChooseCustomerScreen(NavigationState())
                }
            }
        }
    }
}
