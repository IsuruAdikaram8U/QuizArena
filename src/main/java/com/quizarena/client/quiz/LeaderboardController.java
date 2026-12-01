package com.quizarena.client.quiz;

import com.quizarena.client.UiTransitions;
import javafx.beans.property.ReadOnlyIntegerWrapper;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.css.PseudoClass;
import javafx.fxml.FXML;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableRow;
import javafx.scene.control.TableView;
import javafx.scene.layout.HBox;

import java.util.List;
import java.util.Map;

public final class LeaderboardController {
    private static final PseudoClass SELF = PseudoClass.getPseudoClass("self");

    @FXML private Label heading;
    @FXML private TableView<Row> leaderboardTable;
    @FXML private TableColumn<Row, Number> rank;
    @FXML private TableColumn<Row, String> player;
    @FXML private TableColumn<Row, Number> score;
    private String currentPlayerId;

    public record Row(int rank, String playerId, String playerName, int score) {
        public Row(int rank, String playerName, int score) {
            this(rank, "", playerName, score);
        }
    }

    void setCurrentPlayerId(String playerId) {
        this.currentPlayerId = playerId;
        leaderboardTable.refresh();
    }

    @FXML private void initialize() {
        leaderboardTable.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        rank.setCellValueFactory(cell -> new ReadOnlyIntegerWrapper(cell.getValue().rank()));
        player.setCellValueFactory(cell -> new ReadOnlyStringWrapper(cell.getValue().playerName()));
        score.setCellValueFactory(cell -> new ReadOnlyIntegerWrapper(cell.getValue().score()));

        rank.setCellFactory(column -> new TableCell<>() {
            @Override protected void updateItem(Number value, boolean empty) {
                super.updateItem(value, empty);
                if (empty || value == null) {
                    setText(null);
                    setGraphic(null);
                    return;
                }
                int r = value.intValue();
                Node cup = UiTransitions.trophyCup(r);
                if (cup != null) {
                    var label = new Label(Integer.toString(r));
                    label.getStyleClass().addAll("leader-rank-num", "leader-rank-" + r);
                    var box = new HBox(7, cup, label);
                    box.setAlignment(Pos.CENTER_LEFT);
                    setText(null);
                    setGraphic(box);
                } else {
                    var label = new Label(Integer.toString(r));
                    label.getStyleClass().add("leader-rank-num");
                    var box = new HBox(label);
                    box.setAlignment(Pos.CENTER_LEFT);
                    setText(null);
                    setGraphic(box);
                }
            }
        });

        player.setCellFactory(column -> new TableCell<>() {
            @Override protected void updateItem(String name, boolean empty) {
                super.updateItem(name, empty);
                if (empty || name == null) {
                    setText(null);
                    setGraphic(null);
                    return;
                }
                int idx = getIndex();
                Row row = idx >= 0 && idx < getTableView().getItems().size()
                        ? getTableView().getItems().get(idx)
                        : null;
                if (row != null && isCurrentPlayer(row)) {
                    var nameLabel = new Label(name);
                    nameLabel.getStyleClass().add("leaderboard-self-name");
                    var youBadge = new Label("(You)");
                    youBadge.getStyleClass().add("leaderboard-you-badge");
                    var box = new HBox(7, nameLabel, youBadge);
                    box.setAlignment(Pos.CENTER_LEFT);
                    setText(null);
                    setGraphic(box);
                } else {
                    setText(name);
                    setGraphic(null);
                }
            }
        });

        leaderboardTable.setRowFactory(table -> new TableRow<>() {
            @Override protected void updateItem(Row item, boolean empty) {
                super.updateItem(item, empty);
                pseudoClassStateChanged(SELF, !empty && item != null && isCurrentPlayer(item));
            }
        });

        leaderboardTable.setPlaceholder(new Label("Scores appear after the first round."));
    }

    private boolean isCurrentPlayer(Row row) {
        return currentPlayerId != null && !currentPlayerId.isEmpty() && currentPlayerId.equals(row.playerId());
    }

    void show(Map<String, Object> payload, boolean finished) {
        var entries = (List<?>) payload.get("entries");
        var rows = entries.stream().map(value -> {
            var entry = (Map<?, ?>) value;
            String id = entry.get("playerId") instanceof String pid ? pid : "";
            return new Row(((Number) entry.get("rank")).intValue(), id, (String) entry.get("playerName"),
                    ((Number) entry.get("score")).intValue());
        }).toList();
        leaderboardTable.getItems().setAll(rows);
        heading.setText(finished ? "Final results — saved" : "Leaderboard");
    }
}
