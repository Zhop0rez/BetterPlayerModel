package com.elfmcys.yesstevemodel.util;

import com.elfmcys.yesstevemodel.mixin.common.LivingEntitySwingStateAccessor;
import com.elfmcys.yesstevemodel.mixin.common.SwingStateAccessor;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;

public class SwingUtil {

    // 26.3: поля swinging/swingingArm/swingTime и getAttackAnim заменены приватным SwingState + getSwingAnimation
    public static boolean isSwinging(LivingEntity entity) {
        return entity.isSwinging();
    }

    public static InteractionHand getSwingingArm(LivingEntity entity) {
        LivingEntity.SwingDescription swing = entity.getCurrentSwing();
        return swing == null ? InteractionHand.MAIN_HAND : swing.hand();
    }

    // Аналог старого LivingEntity.swingTime (0 в первый тик после старта свинга).
    // Нельзя считать через getSwingAnimation(): при повторном таком же свинге (непрерывная добыча)
    // SwingState.start() не сбрасывает animation, getAnimation() "заворачивается" и отдаёт 1.0,
    // из-за чего swingTime никогда не становился 0 и анимация свинга играла только один раз (issue #21).
    public static int getSwingTime(LivingEntity entity) {
        if (!entity.isSwinging()) {
            return 0;
        }
        LivingEntity.SwingState state = ((LivingEntitySwingStateAccessor) entity).ysm$getSwingState();
        return Math.max(0, ((SwingStateAccessor) state).ysm$getTicks() - 1);
    }

    public static float getSwingProgress(LivingEntity entity, float partialTick) {
        return entity.getSwingAnimation(partialTick);
    }
}
