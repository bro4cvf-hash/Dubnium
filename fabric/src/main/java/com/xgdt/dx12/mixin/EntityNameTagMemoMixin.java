package com.xgdt.dx12.mixin;

import com.xgdt.dx12.entity.NameTagReuse;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Stores memoized static name-tag and below-name score-text {@link Component} snapshots on each
 * {@link Entity} instance.
 */
@Mixin(value = Entity.class, remap = false)
public abstract class EntityNameTagMemoMixin implements NameTagReuse.Memo {
    @Unique
    private Component dx12$nameTag;

    @Unique
    private Component dx12$scoreText;

    @Override
    public Component dx12$reuseNameTag(Component nameTag) {
        if (NameTagReuse.matches(this.dx12$nameTag, nameTag)) {
            return this.dx12$nameTag;
        }
        this.dx12$nameTag = NameTagReuse.remembered(nameTag);
        return this.dx12$nameTag != null ? this.dx12$nameTag : nameTag;
    }

    @Override
    public Component dx12$reuseScoreText(Component scoreText) {
        if (NameTagReuse.matches(this.dx12$scoreText, scoreText)) {
            return this.dx12$scoreText;
        }
        this.dx12$scoreText = NameTagReuse.remembered(scoreText);
        return this.dx12$scoreText != null ? this.dx12$scoreText : scoreText;
    }
}
