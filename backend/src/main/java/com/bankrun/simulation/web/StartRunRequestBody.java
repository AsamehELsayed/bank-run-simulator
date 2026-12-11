package com.bankrun.simulation.web;

import tools.jackson.databind.JsonNode;

record StartRunRequestBody(Long seed, Integer customers, Integer durationHours, JsonNode policy) {}
