// Top-level build file.
//
// The toolchain versions below are pinned to what is available in this environment so that the
// project builds offline. See README.md ("Как собрать") for how to bump them.

plugins {
    // AGP 9 включает поддержку Kotlin «из коробки» (встроенный Kotlin-плагин), поэтому
    // org.jetbrains.kotlin.android здесь НЕ применяется: попытка применить его поверх AGP 9
    // падает с «Cannot add extension with name 'kotlin', as there is an extension already
    // registered with that name». Компилятор настраивается в блоке android { kotlin { ... } }.
    id("com.android.application") version "9.2.1" apply false
}
