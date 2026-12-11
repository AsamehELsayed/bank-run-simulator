package com.bankrun.simulation.web;

import tools.jackson.databind.JsonNode;

record ScenarioResponseBody(long id, String code, String name, String description, boolean builtIn,
                            String paramsSha256, JsonNode params) {}
