/*
 * Copyright (C) [2026] smartboot [zhengjunweimail@163.com]
 *
 * Licensed under the Apache License, Version 2.0.
 */
package tech.smartboot.ferry.core.route;

import org.junit.Assert;
import org.junit.Test;
import tech.smartboot.ferry.core.config.ConfigLoader;
import tech.smartboot.ferry.core.config.FerryConfig;

import java.util.HashSet;
import java.util.Set;

/**
 * The model router is independent from HTTP protocol handling and network I/O.
 */
public class ModelRouterTest {
    @Test
    public void fallbackIsAppendedAndDuplicateRoutesAreRemoved() {
        String yaml = ""
                + "services:\n"
                + "  - name: primary\n"
                + "    base-url: http://127.0.0.1:19181/v1\n"
                + "  - name: backup\n"
                + "    base-url: http://127.0.0.1:19182/v1\n"
                + "model-apis:\n"
                + "  - name: chat\n"
                + "    models:\n"
                + "      - name: public-model\n"
                + "        providers:\n"
                + "          - service: primary\n"
                + "            model: upstream-model\n"
                + "    fallback:\n"
                + "      - service: primary\n"
                + "        model: upstream-model\n"
                + "      - service: backup\n";
        FerryConfig config = ConfigLoader.load(yaml);
        ModelRouter router = new ModelRouter(config.modelApis().get(0));

        java.util.List<tech.smartboot.ferry.core.config.RouteStrategy> candidates = router.plan("public-model");

        Assert.assertEquals(2, candidates.size());
        Set<String> routes = new HashSet<String>();
        for (tech.smartboot.ferry.core.config.RouteStrategy candidate : candidates) {
            routes.add(candidate.provider() + "/" + candidate.upstreamModel());
        }
        Assert.assertTrue(routes.contains("primary/upstream-model"));
        Assert.assertTrue(routes.contains("backup/public-model"));
        try {
            candidates.add(new tech.smartboot.ferry.core.config.RouteStrategy("illegal", "mutation", 0));
            Assert.fail("route plan must be immutable");
        } catch (UnsupportedOperationException expected) {
            // expected
        }
    }

    @Test
    public void zeroWeightProviderIsOnlyUsedAfterPositiveWeightProvider() {
        FerryConfig config = ConfigLoader.load(""
                + "services:\\n"
                + "  - name: disabled\\n"
                + "    base-url: http://127.0.0.1:19181/v1\\n"
                + "  - name: primary\\n"
                + "    base-url: http://127.0.0.1:19182/v1\\n"
                + "model-apis:\\n"
                + "  - name: chat\\n"
                + "    models:\\n"
                + "      - name: public-model\\n"
                + "        providers:\\n"
                + "          - service: disabled\\n"
                + "            weight: 0\\n"
                + "          - service: primary\\n"
                + "            weight: 100\\n");
        java.util.List<tech.smartboot.ferry.core.config.RouteStrategy> candidates =
                new ModelRouter(config.modelApis().get(0)).plan("public-model");
        Assert.assertEquals("primary", candidates.get(0).provider());
        Assert.assertEquals("disabled", candidates.get(1).provider());
    }

    @Test
    public void modelsEndpointEscapesConfiguredModelNames() {
        FerryConfig config = ConfigLoader.load(""
                + "services:\n"
                + "  - name: primary\n"
                + "    base-url: http://127.0.0.1:19181/v1\n"
                + "model-apis:\n"
                + "  - name: chat\n"
                + "    models:\n"
                + "      - name: 'model\"quoted'\n"
                + "        providers:\n"
                + "          - service: primary\n");
        String json = config.modelApis().get(0).modelsJson();
        Assert.assertTrue(json.contains("model\\\"quoted"));
    }

    @Test
    public void unknownModelProducesNoCandidates() {
        FerryConfig config = ConfigLoader.load(""
                + "services:\n"
                + "  - name: primary\n"
                + "    base-url: http://127.0.0.1:19181/v1\n"
                + "model-apis:\n"
                + "  - name: chat\n"
                + "    models:\n"
                + "      - name: public-model\n"
                + "        providers:\n"
                + "          - service: primary\n");
        ModelRouter router = new ModelRouter(config.modelApis().get(0));
        Assert.assertTrue(router.plan("not-configured").isEmpty());
    }
}
