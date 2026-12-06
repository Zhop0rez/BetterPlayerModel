package com.elfmcys.yesstevemodel.geckolib3.core.builder;

import com.elfmcys.yesstevemodel.geckolib3.core.molang.util.StringPool;
import it.unimi.dsi.fastutil.ints.Int2ReferenceMap;
import it.unimi.dsi.fastutil.ints.Int2ReferenceMaps;
import it.unimi.dsi.fastutil.ints.Int2ReferenceOpenHashMap;

import java.util.Arrays;
import java.util.stream.Collectors;

/**
 * Animation controller parsing
 */
public class AnimationController {
    // initial_state
    private final int stateId;

    // Controller contents
    private final Int2ReferenceMap<AnimationState> states;

    public AnimationController(String initialState, AnimationState[] animationStates) {
        this.stateId = StringPool.computeIfAbsent(initialState);
        // Раньше Collectors.toMap бросал IllegalStateException на повторяющемся имени
        // состояния, и модель не загружалась целиком. Теперь берётся первое состояние.
        Int2ReferenceOpenHashMap<AnimationState> map = new Int2ReferenceOpenHashMap<>(animationStates.length);
        for (AnimationState state : animationStates) {
            if (state == null) {
                continue;
            }
            if (map.putIfAbsent(state.getHashId(), state) != null) {
                com.elfmcys.yesstevemodel.YesSteveModel.LOGGER.warn("[BPM] Duplicate animation controller state '{}' ignored (first definition wins)", StringPool.getString(state.getHashId()));
            }
        }
        this.states = Int2ReferenceMaps.unmodifiable(map);
    }

    public int getStateId() {
        return this.stateId;
    }

    public Int2ReferenceMap<AnimationState> getStates() {
        return this.states;
    }
}
