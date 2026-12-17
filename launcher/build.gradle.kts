plugins {
    // Kotlin is provided by AGP 9's built-in Kotlin support (KGP pinned by AGP),
    // so we no longer apply org.jetbrains.kotlin.android ourselves.
    id("com.android.application") version "9.5.3" apply false
    id("com.diffplug.spotless") version "8.12.0"
}

spotless {
    java {
        target(
            "../external/bootstrap/src/**/*.java",
            "../external/frenchpress/src/**/*.java",
        )
        // 120 columns, short lambdas and chains kept on one line.
        palantirJavaFormat("2.103.0")
    }

    kotlin {
        target("**/*.kt", "**/*.kts")
        targetExclude("**/build/**", "**/out/**", "**/external/**")
        ktlint().editorConfigOverride(
            mapOf(
                "standard:max-line-length" to "disabled",
                "standard:if-else-wrapping" to "disabled",
                "standard:value-argument-comment" to "disabled",
                "standard:value-parameter-comment" to "disabled",
                "standard:no-consecutive-comments" to "disabled",
            ),
        )
    }

    format("misc") {
        target("**/*.xml", "**/*.json", "**/*.yml", "**/*.yaml", "**/*.md")
        targetExclude("**/build/**", "**/out/**", "**/external/**")
        trimTrailingWhitespace()
        indentWithSpaces()
        endWithNewline()
    }
}
