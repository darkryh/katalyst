package com.example.tools;

import ai.koog.agents.core.tools.annotations.LLMDescription;
import ai.koog.agents.core.tools.annotations.Tool;
import ai.koog.agents.core.tools.reflect.ToolSet;

/** A Java base class whose tool is only reachable through its Kotlin subclass. */
public abstract class Clock implements ToolSet {
    @Tool
    @LLMDescription("Tell the opening hour")
    public int opens() {
        return 9;
    }
}
