val reflexVersion: String by project

// Compile-time view of the Reflex types exposed by published framework signatures.
dependencies {
    implementation("org.tabooproject.reflex:reflex:$reflexVersion") { isTransitive = false }
    implementation("org.tabooproject.reflex:analyser:$reflexVersion") { isTransitive = false }
}
