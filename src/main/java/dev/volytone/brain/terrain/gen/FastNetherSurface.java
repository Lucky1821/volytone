package dev.volytone.brain.terrain.gen;

import net.minecraft.block.BlockState;
import net.minecraft.util.dynamic.CodecHolder;
import net.minecraft.world.gen.surfacebuilder.MaterialRules;
import net.minecraft.world.gen.surfacebuilder.VanillaSurfaceRules;

/**
 * The Nether's surface rules, with the same result for less work. The game asks them for every block of netherrack of a
 * chunk (some 14 000), and that was two thirds of the prediction's time. But in the vanilla Nether rules
 * ({@link VanillaSurfaceRules#createNetherSurfaceRule}) everything but the bedrock (y 4 and below, 123 and up) and the
 * last rule (netherrack) only counts within the surface depth of a floor or a ceiling: "stone depth" at most
 * 1 + run depth (no secondary depth in them). Deeper blocks come out netherrack whatever, and they are netherrack already:
 * the rules aren't asked there. Nor is netherrack written again on netherrack (vanilla does: 14% of its time).
 * <p>
 * Only for the vanilla rules: {@link #wrap} gives them back as they are when they are not equal to those.
 */
final class FastNetherSurface {
    private FastNetherSurface() {
    }

    /** The given rules, quicker if they are the vanilla Nether's; defaultState is the Nether's netherrack. */
    static MaterialRules.MaterialRule wrap(MaterialRules.MaterialRule rules, BlockState defaultState) {
        if (!isVanillaNether(rules)) return rules;
        return new MaterialRules.MaterialRule() {
            @Override
            public CodecHolder<? extends MaterialRules.MaterialRule> codec() {
                return rules.codec();
            }

            @Override
            public MaterialRules.BlockStateRule apply(MaterialRules.MaterialRuleContext ctx) {
                MaterialRules.BlockStateRule rule = rules.apply(ctx);
                // (the game only asks for blocks that are its default block, netherrack: null leaves them so)
                return (x, y, z) -> {
                    int near = Math.max(1, 1 + ctx.runDepth);
                    if (y >= 5 && y <= 121 && ctx.stoneDepthAbove > near && ctx.stoneDepthBelow > near) return null;
                    BlockState s = rule.tryApply(x, y, z);
                    return s == defaultState ? null : s;
                };
            }
        };
    }

    private static volatile Boolean vanilla;
    private static volatile MaterialRules.MaterialRule checked;

    static boolean isVanillaNether(MaterialRules.MaterialRule rules) {
        if (checked != rules) {
            vanilla = rules.equals(VanillaSurfaceRules.createNetherSurfaceRule());
            checked = rules;
        }
        return vanilla;
    }
}
