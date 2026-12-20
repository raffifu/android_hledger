// Minimal stand-ins for the few androidx.activity and Android-only Compose APIs the app's Android glue
// uses, with the same signatures, so it can be compile-checked without Google's Maven repository.
@file:Suppress("unused", "UNUSED_PARAMETER")
package androidx.activity

open class ComponentActivity : android.app.Activity() {
    val onBackPressedDispatcher: OnBackPressedDispatcher = OnBackPressedDispatcher()
    fun <I, O> registerForActivityResult(
        contract: androidx.activity.result.contract.ActivityResultContract<I, O>,
        callback: androidx.activity.result.ActivityResultCallback<O>,
    ): androidx.activity.result.ActivityResultLauncher<I> = TODO()
}

abstract class OnBackPressedCallback(enabled: Boolean) {
    var isEnabled: Boolean = enabled
    abstract fun handleOnBackPressed()
}

class OnBackPressedDispatcher {
    fun addCallback(owner: Any, callback: OnBackPressedCallback) {}
    fun onBackPressed() {}
}

fun ComponentActivity.enableEdgeToEdge() {}
