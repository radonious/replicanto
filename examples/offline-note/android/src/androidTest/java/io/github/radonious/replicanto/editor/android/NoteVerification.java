package io.github.radonious.replicanto.editor.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Objects;

public final class NoteVerification extends Instrumentation {
    private Bundle arguments;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        this.arguments = Objects.requireNonNull(arguments);
        start();
    }

    @Override
    public void onStart() {
        Bundle result = new Bundle();
        try {
            verify();
            result.putString("stream", "\nReplicanto Android OK\n");
            finish(Activity.RESULT_OK, result);
        } catch (RuntimeException | AssertionError failure) {
            result.putString("stream", "\n" + failure + "\n");
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void verify() {
        Intent intent = new Intent(getTargetContext(), NoteActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity activity = startActivitySync(intent);
        try {
            ViewGroup root = activity.findViewById(android.R.id.content);
            LinearLayout form = (LinearLayout) root.getChildAt(0);
            TextView content = (TextView) form.getChildAt(0);
            String phase = arguments.getString("phase", "");
            if (phase.equals("insert")) {
                EditText text = findField(form, "Текст для вставки");
                Button insert = findButton(form, "Вставить");
                expectText(content, "");
                runOnMainSync(() -> {
                    text.setText("A");
                    insert.performClick();
                });
                expectText(content, "A");
                return;
            }
            if (phase.equals("publish")) {
                expectText(content, "A");
            } else if (!phase.equals("sync")) {
                throw new AssertionError("Неизвестный этап " + phase);
            }
            Button sync = findButton(form, "Синхронизировать");
            EditText endpoint = findField(form, "URL обмена");
            TextView status = (TextView) form.getChildAt(form.getChildCount() - 1);
            runOnMainSync(() -> {
                endpoint.setText(arguments.getString("endpoint"));
                sync.performClick();
            });
            long deadline = SystemClock.elapsedRealtime() + 90_000;
            boolean[] complete = {false};
            while (SystemClock.elapsedRealtime() < deadline) {
                runOnMainSync(() -> complete[0] = sync.isEnabled());
                if (complete[0]) break;
                SystemClock.sleep(250);
            }
            if (!complete[0]) throw new AssertionError("Обмен Android не завершился");
            expectText(status, "");
            expectText(content, arguments.getString("expected", "A"));
        } finally {
            runOnMainSync(activity::finish);
        }
    }

    private void expectText(TextView view, String expected) {
        String[] actual = new String[1];
        runOnMainSync(() -> actual[0] = view.getText().toString());
        if (!expected.equals(actual[0])) {
            throw new AssertionError("Ожидали «" + expected + "», получили «" + actual[0] + "»");
        }
    }

    private static EditText findField(LinearLayout form, String hint) {
        for (int index = 0; index < form.getChildCount(); index++) {
            View child = form.getChildAt(index);
            if (child instanceof EditText && hint.contentEquals(((EditText) child).getHint())) {
                return (EditText) child;
            }
        }
        throw new AssertionError("Поле отсутствует: " + hint);
    }

    private static Button findButton(LinearLayout form, String label) {
        for (int index = 0; index < form.getChildCount(); index++) {
            View child = form.getChildAt(index);
            if (child instanceof Button && label.contentEquals(((Button) child).getText())) {
                return (Button) child;
            }
        }
        throw new AssertionError("Кнопка отсутствует: " + label);
    }
}
