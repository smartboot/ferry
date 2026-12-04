/*
 * Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 * Licensed under the Apache License, Version 2.0.
 */
package tech.smartboot.ferry;

import org.junit.Assert;
import org.junit.Test;
import tech.smartboot.ferry.core.config.ConfigLoader;
import tech.smartboot.ferry.core.config.FerryConfig;
import tech.smartboot.ferry.provider.ProviderRegistry;

/**
 * Verifies that validated provider declarations become runtime connections
 * during registry initialization rather than failing on the first request.
 */
public class ProviderRegistryTest {
    @Test
    public void initializesConfiguredProviders() {
        String yaml = ""
                + "services:\n"
                + "  - name: mock\n"
                + "    base-url: http://127.0.0.1:19181/v1\n"
                + "model-apis:\n"
                + "  - name: chat\n"
                + "    models:\n"
                + "      - name: test-model\n"
                + "        providers:\n"
                + "          - service: mock\n";
        FerryConfig config = ConfigLoader.load(yaml);
        ProviderRegistry registry = new ProviderRegistry();
        registry.setConfig(config);
        registry.init();
        try {
            Assert.assertTrue(registry.isReady());
            Assert.assertNotNull(registry.connection("mock"));
            Assert.assertNull(registry.connection("missing"));
        } finally {
            registry.close();
            Assert.assertFalse(registry.isReady());
        }
    }
}
