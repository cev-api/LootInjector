plugins {
    base
}

allprojects {
    group = "dev.cevapi.lootinjector"
    version = "0.0.4"
}

subprojects {
    apply(plugin = "java")

    extensions.configure<org.gradle.api.plugins.JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(25))
        }
    }

    // Paper 1.21.11 runs on Java 21, so keep bytecode at 21 to share one jar between 1.21.11 and 26.4.
    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.release.set(21)
    }
}
