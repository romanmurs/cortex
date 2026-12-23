dependencies {
    // Keep CPU inference free of the 1DS startup path, including before setTelemetry(false).
    add("implementation", "com.microsoft.onnxruntime:onnxruntime:1.24.3")
    // The JNI binding is self-contained. No DJL engines, model hub or cloud discovery.
    add("implementation", "ai.djl.huggingface:tokenizers:0.41.0") { isTransitive = false }
}

tasks.withType<Test>().configureEach {
    // A cached test run without the optional model cannot certify real inference.
    val model = providers.environmentVariable("CORTEX_TEST_MODEL")
    inputs.property("model", model.orElse(""))
    if (model.isPresent) outputs.upToDateWhen { false }
}
