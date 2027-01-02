package com.hacrubin.hacbox.ui.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.nio.charset.StandardCharsets

class FloatingGlassDockApiCompatTest {

    @Test
    fun createCapsuleRimBrushFactory_onJvmLowApiReturnsFallbackWithoutLoadingRuntimeShader() {
        // The Android stub on the JVM reports SDK_INT = 0. DEX checks cover API 26–34.
        val factory = createCapsuleRimBrushFactory()
        assertSame(FallbackCapsuleRimBrushFactory, factory)
        assertNull(factory.create(edgeWidthPx = 4f, edgeAlpha = 0.80f, shadowFadeIn = 0.10f))
        assertNull(factory.create(edgeWidthPx = 6f, edgeAlpha = 0.24f, shadowFadeIn = 0.02f))
    }

    @Test
    fun floatingGlassDockKtBytecode_hasZeroReferencesToRuntimeShaderOrApi33BrushTypes() {
        val dockKtClass = Class.forName("com.hacrubin.hacbox.ui.components.FloatingGlassDockKt")
        val rawClassBytes = dockKtClass.getResourceAsStream("FloatingGlassDockKt.class")?.use { it.readBytes() }
            ?: error("Could not read FloatingGlassDockKt.class bytecode")
        val asciiView = String(rawClassBytes, StandardCharsets.ISO_8859_1)

        // Issue #28 regression guard: FloatingGlassDockKt must never emit check-cast or direct
        // constant-pool entries for RuntimeShader or @RequiresApi(33) brush/factory classes.
        assertFalse(
            "FloatingGlassDockKt.class must not reference android/graphics/RuntimeShader",
            asciiView.contains("android/graphics/RuntimeShader"),
        )
        assertFalse(
            "FloatingGlassDockKt.class must not reference ColorOsCapsuleRimBrush",
            asciiView.contains("ColorOsCapsuleRimBrush"),
        )
        assertFalse(
            "FloatingGlassDockKt.class must not reference Api33CapsuleRimBrushFactory",
            asciiView.contains("Api33CapsuleRimBrushFactory"),
        )

        val factoryClass = CapsuleRimBrushFactory::class.java
        for (method in factoryClass.declaredMethods) {
            assertFalse(method.returnType.name.contains("RuntimeShader"))
            for (param in method.parameterTypes) {
                assertFalse(param.name.contains("RuntimeShader"))
            }
        }
    }
}
