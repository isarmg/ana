pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        val bundledMaven = settingsDir.resolve("../../third-party/android-maven")
        val bundledConfigurations = arrayOf("releaseCompileClasspath", "releaseRuntimeClasspath")
        maven {
            name = "anaBundledGoogle"
            url = uri(bundledMaven.resolve("google"))
            content { onlyForConfigurations(*bundledConfigurations) }
        }
        maven {
            name = "anaBundledMavenCentral"
            url = uri(bundledMaven.resolve("central"))
            content { onlyForConfigurations(*bundledConfigurations) }
        }
        google { content { notForConfigurations(*bundledConfigurations) } }
        mavenCentral { content { notForConfigurations(*bundledConfigurations) } }
    }
}

rootProject.name = "ana"
include(":app")
