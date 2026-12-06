package com.elfmcys.yesstevemodel.geckolib3.core.keyframe.bone;

import com.elfmcys.yesstevemodel.geckolib3.core.molang.value.FloatValue;
import com.elfmcys.yesstevemodel.geckolib3.core.molang.value.IValue;
import com.elfmcys.yesstevemodel.molang.runtime.ExpressionEvaluator;
import org.joml.Vector3f;

public class Vector3v {

    private final IValue x;

    private final IValue y;

    private final IValue z;

    /** Все три компоненты - константы: вычисление сводится к target.set(...) без обращения к Molang. */
    private final boolean constant;
    private final float cx;
    private final float cy;
    private final float cz;

    public Vector3v(IValue x, IValue y, IValue z) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.constant = x instanceof FloatValue && y instanceof FloatValue && z instanceof FloatValue;
        this.cx = x instanceof FloatValue fx ? fx.value() : 0.0f;
        this.cy = y instanceof FloatValue fy ? fy.value() : 0.0f;
        this.cz = z instanceof FloatValue fz ? fz.value() : 0.0f;
    }

    public Vector3f eval(ExpressionEvaluator<?> evaluator) {
        return eval(evaluator, new Vector3f());
    }

    public Vector3f eval(ExpressionEvaluator<?> evaluator, Vector3f target) {
        if (constant) {
            return target.set(cx, cy, cz);
        }
        return target.set(x.evalAsFloat(evaluator),
                y.evalAsFloat(evaluator),
                z.evalAsFloat(evaluator));
    }
}
