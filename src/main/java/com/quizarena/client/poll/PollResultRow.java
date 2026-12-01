package com.quizarena.client.poll;

import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.Labeled;
import javafx.scene.control.ProgressBar;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

/** One horizontal bar with its vote count and share, used by both poll screens. */
public final class PollResultRow extends VBox {
    private final Label count = new Label();
    private final Label share = new Label();
    private final ProgressBar meter = new ProgressBar(0);
    private final String option;

    public PollResultRow(String id, Labeled title) {
        super(9);
        option = title.getText();
        setId("pollResult-" + id);
        getStyleClass().add("poll-option");
        title.setMaxWidth(Double.MAX_VALUE);
        title.setMinWidth(0);
        title.setWrapText(true);
        HBox.setHgrow(title, Priority.ALWAYS);

        count.getStyleClass().add("option-count");
        share.getStyleClass().add("option-share");
        share.setId("pollShare-" + id);
        count.setMinWidth(USE_PREF_SIZE);
        share.setMinWidth(USE_PREF_SIZE);
        var heading = new HBox(8, title, count, share);
        heading.setAlignment(Pos.CENTER_LEFT);

        meter.setId("pollMeter-" + id);
        meter.setMaxWidth(Double.MAX_VALUE);
        meter.getStyleClass().add("result-meter");
        getChildren().addAll(heading, meter);
        update(0, 0);
    }

    public void update(int votes, long total) {
        double fraction = total == 0 ? 0 : (double) votes / total;
        String percentage = Math.round(fraction * 100) + "%";
        count.setText(voteCount(votes));
        share.setText(percentage);
        meter.setProgress(fraction);
        meter.setAccessibleText(option + ", " + count.getText() + ", " + percentage + " of votes");
    }

    public static String voteCount(long votes) {
        return votes + (votes == 1 ? " vote" : " votes");
    }
}
