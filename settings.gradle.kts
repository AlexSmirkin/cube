// ВАЖНО: этот файл написан на Kotlin DSL и требует Gradle 8.4+ (используется pluginManagement
// + dependencyResolutionManagement). Если Android Studio запустит проект на своём старом
// встроенном Gradle, вы увидите невнятную ошибку вида
//   Unable to find method ''void Settings_gradle.<init>(...)''
// Это не поломка кэша — это несовпадение версий. Лечится тем, что проект собирается своим
// wrapper'ом: ./gradlew (Gradle 9.4.1, зафиксирован в gradle/wrapper/gradle-wrapper.properties).
// В Android Studio: Settings → Build, Execution, Deployment → Build Tools → Gradle →
//   "Use Gradle from: gradle-wrapper.properties file"  (НЕ «Specified location»).
//
// Проверка ниже печатает понятное объяснение вместо загадочной ошибки при несовместимой версии.
val minimumGradle = GradleVersion.version("8.4")
check(GradleVersion.current() >= minimumGradle) {
    """
    Проект требует Gradle ${minimumGradle.version} или новее, запущен ${GradleVersion.current()}.

    Скорее всего Android Studio использует собственный встроенный Gradle вместо wrapper'а.
    Что сделать:
      1. Settings → Build, Execution, Deployment → Build Tools → Gradle
         → Use Gradle from: "gradle-wrapper.properties file"
      2. Settings → Build, Execution, Deployment → Build Tools → Gradle → Gradle JDK
         → выбрать JDK 17 или новее (подходит встроенный JBR).
      3. File → Sync Project with Gradle Files
    Либо собрать из терминала: ./gradlew :app:assembleDebug
    """.trimIndent()
}

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "cube-connect"
include(":app")
