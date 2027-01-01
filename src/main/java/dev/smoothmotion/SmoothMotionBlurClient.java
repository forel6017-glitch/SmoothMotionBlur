package dev.smoothmotion;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

public final class SmoothMotionBlurClient implements ClientModInitializer {
    private static final MotionBlurRenderer RENDERER = new MotionBlurRenderer();

    private static KeyBinding toggleKey;
    private static KeyBinding modeKey;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.smoothmotionblur.toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_B,
                KeyBinding.Category.MISC
        ));
        modeKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.smoothmotionblur.mode",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_V,
                KeyBinding.Category.MISC
        ));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (toggleKey.wasPressed()) {
                RENDERER.setEnabled(!RENDERER.isEnabled());
                client.inGameHud.setOverlayMessage(
                        Text.literal("SmoothMotion Blur: " + (RENDERER.isEnabled() ? "ON" : "OFF")),
                        false
                );
            }
            while (modeKey.wasPressed()) {
                RENDERER.nextMode();
                client.inGameHud.setOverlayMessage(
                        Text.literal("SmoothMotion Blur: " + RENDERER.getModeName()),
                        false
                );
            }
        });

        WorldRenderEvents.END_MAIN.register(context -> RENDERER.renderWorldFrame());

        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> RENDERER.close());
    }
}
