package com.example

import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.ui.LumenRawViewModel
import com.example.ui.screens.CameraViewfinderScreen
import com.example.ui.screens.GalleryScreen
import com.example.ui.screens.PhotoEditorScreen
import com.example.ui.theme.LumenRawTheme

object LumenRoutes {
    const val VIEWFINDER = "viewfinder"
    const val GALLERY = "gallery"
    const val EDITOR = "editor/{photoId}"

    fun editorRoute(photoId: String) = "editor/$photoId"
}

class MainActivity : ComponentActivity() {
    private var activeViewModel: LumenRawViewModel? = null
    private var isViewfinderActive: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        setContent {
            LumenRawTheme {
                val navController = rememberNavController()
                val viewModel: LumenRawViewModel = viewModel()
                activeViewModel = viewModel

                DisposableEffect(navController) {
                    val listener = NavController.OnDestinationChangedListener { _, destination, _ ->
                        isViewfinderActive = destination.route == LumenRoutes.VIEWFINDER
                    }
                    navController.addOnDestinationChangedListener(listener)
                    onDispose {
                        navController.removeOnDestinationChangedListener(listener)
                    }
                }

                NavHost(
                    navController = navController,
                    startDestination = LumenRoutes.VIEWFINDER
                ) {
                    composable(LumenRoutes.VIEWFINDER) {
                        CameraViewfinderScreen(
                            viewModel = viewModel,
                            onOpenGallery = {
                                navController.navigate(LumenRoutes.GALLERY)
                            },
                            onOpenPhotoEditor = { photoId ->
                                navController.navigate(LumenRoutes.editorRoute(photoId))
                            }
                        )
                    }
                    composable(LumenRoutes.GALLERY) {
                        GalleryScreen(
                            viewModel = viewModel,
                            onBack = { navController.popBackStack() },
                            onSelectPhoto = { photoId ->
                                navController.navigate(LumenRoutes.editorRoute(photoId))
                            }
                        )
                    }
                    composable(
                        route = LumenRoutes.EDITOR,
                        arguments = listOf(navArgument("photoId") { type = NavType.StringType })
                    ) { backStackEntry ->
                        val photoId = backStackEntry.arguments?.getString("photoId") ?: return@composable
                        PhotoEditorScreen(
                            photoId = photoId,
                            viewModel = viewModel,
                            onBack = { navController.popBackStack() }
                        )
                    }
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (isViewfinderActive &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            if (event?.repeatCount == 0) {
                activeViewModel?.capturePhoto()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (isViewfinderActive &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }
}
