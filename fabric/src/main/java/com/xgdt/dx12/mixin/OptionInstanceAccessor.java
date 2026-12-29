package com.xgdt.dx12.mixin;

import java.util.function.Function;
import net.minecraft.client.OptionInstance;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link OptionInstance#toString} so staged video settings values can be
 * formatted accurately without mutating live options before Apply is clicked.
 */
@Mixin(OptionInstance.class)
public interface OptionInstanceAccessor<T> {
    @Accessor("toString")
    Function<T, Component> dx12$toString();
}
