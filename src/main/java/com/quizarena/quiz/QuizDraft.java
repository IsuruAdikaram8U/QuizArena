package com.quizarena.quiz;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Validated quiz content shared by the host editor and the secure save command. */
public record QuizDraft(String title, String category, List<QuestionDraft> questions) {
    public static final int MAX_QUESTIONS = 100;
    public static final List<String> OPTION_IDS = List.of("A", "B", "C", "D");

    public QuizDraft {
        title = text(title, "Quiz title", 160);
        category = text(category, "Category", 80);
        questions = List.copyOf(questions);
        if (questions.isEmpty() || questions.size() > MAX_QUESTIONS) {
            throw new IllegalArgumentException("Add between 1 and " + MAX_QUESTIONS + " questions.");
        }
    }

    public record QuestionDraft(String text, Map<String, String> options, String correctOption,
                                int points, int durationSeconds) {
        public QuestionDraft {
            text = QuizDraft.text(text, "Question", 1000);
            if (!options.keySet().equals(Set.copyOf(OPTION_IDS))) {
                throw new IllegalArgumentException("Enter all four options, A through D.");
            }
            var labels = new LinkedHashMap<String, String>();
            for (String option : OPTION_IDS) {
                labels.put(option, QuizDraft.text(options.get(option), "Option " + option, 500));
            }
            options = Map.copyOf(labels);
            if (correctOption == null || !options.containsKey(correctOption)) {
                throw new IllegalArgumentException("Select the correct option.");
            }
            range(points, "Points", 1_000_000);
            range(durationSeconds, "Duration", 600);
        }

        public static QuestionDraft fromPayload(Object value) {
            if (!(value instanceof Map<?, ?> question) || !(question.get("options") instanceof Map<?, ?> choices)
                    || choices.size() != OPTION_IDS.size()) {
                throw new IllegalArgumentException("Each question requires four options.");
            }
            var options = new LinkedHashMap<String, String>();
            for (String option : OPTION_IDS) {
                options.put(option, QuizDraft.text(choices.get(option), "Option " + option, 500));
            }
            return new QuestionDraft(QuizDraft.text(question.get("text"), "Question", 1000), options,
                    QuizDraft.text(question.get("correctOption"), "Correct option", 1),
                    wholeNumber(question.get("points"), "Points"), wholeNumber(question.get("durationSeconds"), "Duration"));
        }

        public Map<String, Object> payload() {
            return Map.of("text", text, "options", options, "correctOption", correctOption,
                    "points", points, "durationSeconds", durationSeconds);
        }
    }

    public static QuizDraft fromPayload(Map<String, Object> payload) {
        if (!(payload.get("questions") instanceof List<?> list) || list.isEmpty() || list.size() > MAX_QUESTIONS) {
            throw new IllegalArgumentException("Add between 1 and " + MAX_QUESTIONS + " questions.");
        }
        var questions = new ArrayList<QuestionDraft>(list.size());
        for (Object question : list) questions.add(QuestionDraft.fromPayload(question));
        return new QuizDraft(text(payload.get("title"), "Quiz title", 160),
                text(payload.get("category"), "Category", 80), questions);
    }

    public Map<String, Object> payload() {
        return Map.of("title", title, "category", category,
                "questions", questions.stream().map(QuestionDraft::payload).toList());
    }

    private static String text(Object value, String label, int maximum) {
        if (value instanceof String text) {
            String trimmed = text.strip();
            if (!trimmed.isEmpty() && trimmed.codePointCount(0, trimmed.length()) <= maximum) return trimmed;
        }
        throw new IllegalArgumentException(label + " must be between 1 and " + maximum + " characters.");
    }

    private static int wholeNumber(Object value, String label) {
        if (value instanceof Integer integer) return integer;
        throw new IllegalArgumentException(label + " must be a whole number.");
    }

    private static void range(int value, String label, int maximum) {
        if (value < 1 || value > maximum) {
            throw new IllegalArgumentException(label + " must be between 1 and " + maximum + ".");
        }
    }
}
