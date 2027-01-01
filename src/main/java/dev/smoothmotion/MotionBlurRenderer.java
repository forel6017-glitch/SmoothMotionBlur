package dev.smoothmotion;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.render.Camera;
import net.minecraft.client.texture.GlTexture;
import net.minecraft.client.texture.GpuTexture;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.nio.IntBuffer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Minimal temporal frame blend. The callback runs at Fabric END_MAIN, while the
 * main world framebuffer is expected to be bound. It verifies the active FBO
 * attachment before changing anything, and skips safely if another renderer
 * uses a different target at this point.
 */
final class MotionBlurRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("SmoothMotionBlur");

    private static final String VERTEX_SOURCE = """
            #version 150
            out vec2 texCoord;
            void main() {
                vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
                texCoord = p;
                gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
            }
            """;

    private static final String FRAGMENT_SOURCE = """
            #version 150
            uniform sampler2D uCurrent;
            uniform sampler2D uHistory;
            uniform float uWeight;
            in vec2 texCoord;
            out vec4 fragColor;
            void main() {
                vec4 current = texture(uCurrent, texCoord);
                vec4 previous = texture(uHistory, texCoord);
                float weight = clamp(uWeight, 0.0, 0.24);
                fragColor = vec4(mix(current.rgb, previous.rgb, weight), current.a);
            }
            """;

    private boolean enabled = true;
    private int mode = 1; // 0=Low, 1=Medium, 2=High

    private int shaderProgram;
    private int vertexArray;
    private int outputFramebuffer;
    private int outputTexture;
    private int historyTexture;
    private int textureWidth;
    private int textureHeight;
    private boolean historyValid;
    private boolean shaderUnavailable;

    private float lastYaw;
    private float lastPitch;
    private boolean lastCameraValid;

    boolean isEnabled() {
        return enabled;
    }

    void setEnabled(boolean enabled) {
        this.enabled = enabled;
        historyValid = false;
        lastCameraValid = false;
    }

    void nextMode() {
        mode = (mode + 1) % 3;
        historyValid = false;
    }

    String getModeName() {
        return switch (mode) {
            case 0 -> "Low";
            case 2 -> "High";
            default -> "Medium";
        };
    }

    private float baseStrength() {
        return switch (mode) {
            case 0 -> 0.075f;
            case 2 -> 0.22f;
            default -> 0.14f;
        };
    }

    void renderWorldFrame() {
        if (!enabled || shaderUnavailable) {
            return;
        }

        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world == null) {
            historyValid = false;
            lastCameraValid = false;
            return;
        }

        Framebuffer main = client.getFramebuffer();
        GpuTexture colorAttachment = main.getColorAttachment();
        if (!(colorAttachment instanceof GlTexture mainTexture)) {
            return;
        }

        int width = main.textureWidth;
        int height = main.textureHeight;
        if (width <= 0 || height <= 0) {
            return;
        }

        int sourceTexture = mainTexture.getGlId();

        // END_MAIN should be executing with the world framebuffer bound.
        int mainFramebuffer = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        if (mainFramebuffer == 0) {
            return;
        }

        int attachedTexture = GL30.glGetFramebufferAttachmentParameteri(
                GL30.GL_DRAW_FRAMEBUFFER,
                GL30.GL_COLOR_ATTACHMENT0,
                GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME
        );
        if (attachedTexture != sourceTexture) {
            return;
        }

        int oldReadFramebuffer = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int oldDrawFramebuffer = mainFramebuffer;
        int oldProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int oldVertexArray = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int oldActiveTexture = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);

        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int oldTexture0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        int oldTexture1 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);

        IntBuffer viewport = BufferUtils.createIntBuffer(4);
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        int oldViewportX = viewport.get(0);
        int oldViewportY = viewport.get(1);
        int oldViewportWidth = viewport.get(2);
        int oldViewportHeight = viewport.get(3);

        boolean blendWasEnabled = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean depthWasEnabled = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean cullWasEnabled = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean scissorWasEnabled = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);

        try {
            ensureProgram();
            if (!ensureTargets(width, height)) {
                return;
            }

            Camera camera = client.gameRenderer.getCamera();
            float yaw = camera.getYaw();
            float pitch = camera.getPitch();

            float cameraDelta = 0.0f;
            if (lastCameraValid) {
                cameraDelta = Math.abs(wrapDegrees(yaw - lastYaw)) + Math.abs(pitch - lastPitch);
            }
            lastYaw = yaw;
            lastPitch = pitch;
            lastCameraValid = true;

            // No camera movement -> no ghosting. Fast turns smoothly reach the preset strength.
            float movementFactor = clamp(cameraDelta * 0.85f, 0.0f, 1.0f);
            float weight = historyValid ? baseStrength() * movementFactor : 0.0f;

            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, outputFramebuffer);
            GL11.glViewport(0, 0, width, height);
            GL11.glDisable(GL11.GL_BLEND);
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glDisable(GL11.GL_SCISSOR_TEST);

            GL20.glUseProgram(shaderProgram);
            GL30.glBindVertexArray(vertexArray);

            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, sourceTexture);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, historyTexture);

            GL20.glUniform1i(GL20.glGetUniformLocation(shaderProgram, "uCurrent"), 0);
            GL20.glUniform1i(GL20.glGetUniformLocation(shaderProgram, "uHistory"), 1);
            GL20.glUniform1f(GL20.glGetUniformLocation(shaderProgram, "uWeight"), weight);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

            // Save the unmodified current frame as history for the next frame.
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, mainFramebuffer);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, historyTexture);
            GL11.glCopyTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, 0, 0, width, height);
            historyValid = true;

            // Present the processed texture into the game's main framebuffer.
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, outputFramebuffer);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, mainFramebuffer);
            GL30.glBlitFramebuffer(
                    0, 0, width, height,
                    0, 0, width, height,
                    GL11.GL_COLOR_BUFFER_BIT,
                    GL11.GL_NEAREST
            );
        } catch (RuntimeException exception) {
            LOGGER.error("Motion blur render pass failed; disabling the effect for this session.", exception);
            shaderUnavailable = true;
        } finally {
            GL20.glUseProgram(oldProgram);
            GL30.glBindVertexArray(oldVertexArray);

            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, oldTexture0);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, oldTexture1);
            GL13.glActiveTexture(oldActiveTexture);

            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, oldReadFramebuffer);
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, oldDrawFramebuffer);

            GL11.glViewport(oldViewportX, oldViewportY, oldViewportWidth, oldViewportHeight);
            setCapability(GL11.GL_BLEND, blendWasEnabled);
            setCapability(GL11.GL_DEPTH_TEST, depthWasEnabled);
            setCapability(GL11.GL_CULL_FACE, cullWasEnabled);
            setCapability(GL11.GL_SCISSOR_TEST, scissorWasEnabled);
        }
    }

    private void ensureProgram() {
        if (shaderProgram != 0) {
            return;
        }

        int vertex = compileShader(GL20.GL_VERTEX_SHADER, VERTEX_SOURCE);
        int fragment = compileShader(GL20.GL_FRAGMENT_SHADER, FRAGMENT_SOURCE);
        int program = GL20.glCreateProgram();
        GL20.glAttachShader(program, vertex);
        GL20.glAttachShader(program, fragment);
        GL20.glLinkProgram(program);

        int linked = GL20.glGetProgrami(program, GL20.GL_LINK_STATUS);
        String log = GL20.glGetProgramInfoLog(program);
        GL20.glDeleteShader(vertex);
        GL20.glDeleteShader(fragment);

        if (linked == GL11.GL_FALSE) {
            GL20.glDeleteProgram(program);
            throw new IllegalStateException("Shader link failed: " + log);
        }

        shaderProgram = program;
        vertexArray = GL30.glGenVertexArrays();
    }

    private int compileShader(int type, String source) {
        int shader = GL20.glCreateShader(type);
        GL20.glShaderSource(shader, source);
        GL20.glCompileShader(shader);

        if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            String log = GL20.glGetShaderInfoLog(shader);
            GL20.glDeleteShader(shader);
            throw new IllegalStateException("Shader compile failed: " + log);
        }
        return shader;
    }

    private boolean ensureTargets(int width, int height) {
        if (outputFramebuffer != 0 && textureWidth == width && textureHeight == height) {
            return true;
        }

        deleteTargets();

        textureWidth = width;
        textureHeight = height;
        historyTexture = createTexture(width, height);
        outputTexture = createTexture(width, height);
        outputFramebuffer = GL30.glGenFramebuffers();

        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, outputFramebuffer);
        GL30.glFramebufferTexture2D(
                GL30.GL_FRAMEBUFFER,
                GL30.GL_COLOR_ATTACHMENT0,
                GL11.GL_TEXTURE_2D,
                outputTexture,
                0
        );
        GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);

        int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
        if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
            LOGGER.error("Could not create motion blur framebuffer (status=0x{}).", Integer.toHexString(status));
            deleteTargets();
            return false;
        }

        historyValid = false;
        return true;
    }

    private int createTexture(int width, int height) {
        int texture = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexImage2D(
                GL11.GL_TEXTURE_2D,
                0,
                GL11.GL_RGBA8,
                width,
                height,
                0,
                GL11.GL_RGBA,
                GL11.GL_UNSIGNED_BYTE,
                (java.nio.ByteBuffer) null
        );
        return texture;
    }

    private void deleteTargets() {
        if (outputFramebuffer != 0) {
            GL30.glDeleteFramebuffers(outputFramebuffer);
            outputFramebuffer = 0;
        }
        if (outputTexture != 0) {
            GL11.glDeleteTextures(outputTexture);
            outputTexture = 0;
        }
        if (historyTexture != 0) {
            GL11.glDeleteTextures(historyTexture);
            historyTexture = 0;
        }
        textureWidth = 0;
        textureHeight = 0;
        historyValid = false;
    }

    void close() {
        deleteTargets();
        if (vertexArray != 0) {
            GL30.glDeleteVertexArrays(vertexArray);
            vertexArray = 0;
        }
        if (shaderProgram != 0) {
            GL20.glDeleteProgram(shaderProgram);
            shaderProgram = 0;
        }
    }

    private static void setCapability(int capability, boolean enabled) {
        if (enabled) {
            GL11.glEnable(capability);
        } else {
            GL11.glDisable(capability);
        }
    }

    private static float wrapDegrees(float angle) {
        angle %= 360.0f;
        if (angle >= 180.0f) {
            angle -= 360.0f;
        }
        if (angle < -180.0f) {
            angle += 360.0f;
        }
        return angle;
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}
