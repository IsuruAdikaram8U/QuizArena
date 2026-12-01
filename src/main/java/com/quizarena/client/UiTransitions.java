package com.quizarena.client;

import javafx.animation.Animation;
import javafx.animation.FadeTransition;
import javafx.animation.Interpolator;
import javafx.animation.ParallelTransition;
import javafx.animation.ScaleTransition;
import javafx.animation.SequentialTransition;
import javafx.animation.TranslateTransition;
import javafx.scene.Node;
import javafx.scene.effect.DropShadow;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.shape.SVGPath;
import javafx.util.Duration;

/**
 * Lightweight, non-blocking JavaFX motion helpers.
 * Safe under rapid state changes and UI tests: any running animation on the same node is stopped
 * cleanly before starting the next, and visibility is never delayed.
 */
public final class UiTransitions {
    private static final Object ACTIVE_KEY = new Object();

    private UiTransitions() {
    }

    /** Subtle fade + upward glide (180 ms) for page/tab/card entrances. */
    public static void enter(Node node) {
        if (node == null) return;
        stop(node);
        node.setOpacity(0);
        node.setTranslateY(10);

        var fade = new FadeTransition(Duration.millis(180), node);
        fade.setFromValue(0);
        fade.setToValue(1);
        fade.setInterpolator(Interpolator.EASE_OUT);

        var slide = new TranslateTransition(Duration.millis(180), node);
        slide.setFromY(10);
        slide.setToY(0);
        slide.setInterpolator(Interpolator.EASE_OUT);

        var combo = new ParallelTransition(fade, slide);
        combo.setOnFinished(event -> reset(node));
        play(node, combo);
    }

    /** Clean fade-in (160 ms) for banners, toolbars, and inline disclosures. */
    public static void fadeIn(Node node) {
        if (node == null) return;
        stop(node);
        node.setOpacity(0);

        var fade = new FadeTransition(Duration.millis(160), node);
        fade.setFromValue(0);
        fade.setToValue(1);
        fade.setInterpolator(Interpolator.EASE_OUT);
        fade.setOnFinished(event -> reset(node));
        play(node, fade);
    }

    /** Smooth fade-out (240 ms) before hiding a transient banner or toast. */
    public static void fadeOut(Node node, Runnable onFinished) {
        if (node == null) return;
        stop(node);

        var fade = new FadeTransition(Duration.millis(240), node);
        fade.setFromValue(node.getOpacity());
        fade.setToValue(0);
        fade.setInterpolator(Interpolator.EASE_IN);
        fade.setOnFinished(event -> {
            reset(node);
            if (onFinished != null) onFinished.run();
        });
        play(node, fade);
    }

    /** Crisp vector Gold / Silver / Bronze trophy cup icon for top-3 leaderboard ranks. */
    public static Node trophyCup(int rank) {
        if (rank < 1 || rank > 3) return null;
        Color fill = switch (rank) {
            case 1 -> Color.web("#ffd54f"); // Gold
            case 2 -> Color.web("#dce4f2"); // Silver
            default -> Color.web("#e69f66"); // Bronze
        };
        var cup = new SVGPath();
        cup.setContent("M19 5h-2V3H7v2H5c-1.1 0-2 .9-2 2v1c0 2.55 1.92 4.63 4.39 4.94"
                + ".63 1.5 1.98 2.63 3.61 2.96V19H7v2h10v-2h-4v-3.1"
                + "c1.63-.33 2.98-1.46 3.61-2.96C19.08 12.63 21 10.55 21 8V7c0-1.1-.9-2-2-2z"
                + "M5 8V7h2v3.82C5.84 10.4 5 9.3 5 8zm14 0c0 1.3-.84 2.4-2 2.82V7h2v1z");
        cup.setFill(fill);
        cup.setScaleX(0.86);
        cup.setScaleY(0.86);
        if (rank == 1) {
            cup.setEffect(new DropShadow(6, Color.rgb(255, 213, 79, 0.45)));
        }
        var box = new StackPane(cup);
        box.setMinSize(18, 18);
        box.setPrefSize(18, 18);
        box.setMaxSize(18, 18);
        return box;
    }

    /** Gentle attention pop (220 ms) for high-priority moments like BUZZ! or rejoin requests. */
    public static void popIn(Node node) {
        if (node == null) return;
        stop(node);
        node.setOpacity(0);
        node.setScaleX(0.96);
        node.setScaleY(0.96);

        var fade = new FadeTransition(Duration.millis(170), node);
        fade.setFromValue(0);
        fade.setToValue(1);
        fade.setInterpolator(Interpolator.EASE_OUT);

        var grow = new ScaleTransition(Duration.millis(170), node);
        grow.setFromX(0.96);
        grow.setFromY(0.96);
        grow.setToX(1.015);
        grow.setToY(1.015);
        grow.setInterpolator(Interpolator.EASE_OUT);

        var settle = new ScaleTransition(Duration.millis(90), node);
        settle.setToX(1.0);
        settle.setToY(1.0);
        settle.setInterpolator(Interpolator.EASE_BOTH);

        var combo = new ParallelTransition(fade, new SequentialTransition(grow, settle));
        combo.setOnFinished(event -> reset(node));
        play(node, combo);
    }

    private static void play(Node node, Animation animation) {
        node.getProperties().put(ACTIVE_KEY, animation);
        animation.play();
    }

    private static void stop(Node node) {
        Object existing = node.getProperties().remove(ACTIVE_KEY);
        if (existing instanceof Animation animation) {
            animation.stop();
        }
        reset(node);
    }

    private static void reset(Node node) {
        node.setOpacity(1);
        node.setTranslateY(0);
        node.setScaleX(1);
        node.setScaleY(1);
    }
}
