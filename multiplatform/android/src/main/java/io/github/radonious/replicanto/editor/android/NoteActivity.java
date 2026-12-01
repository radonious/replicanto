package io.github.radonious.replicanto.editor.android;

import android.app.Activity;
import android.os.Bundle;
import android.text.InputType;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import io.github.radonious.replicanto.editor.LocalNoteKt;
import io.github.radonious.replicanto.editor.OfflineTextSession;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class NoteActivity extends Activity {
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private OfflineTextSession note;
    private TextView content;
    private TextView status;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(16 * getResources().getDisplayMetrics().density);
        form.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars());
            view.setPadding(padding + bars.left, padding + bars.top, padding + bars.right, padding + bars.bottom);
            return insets;
        });
        setContentView(form);

        content = new TextView(this);
        content.setTextSize(24);
        content.setTextIsSelectable(true);
        form.addView(content);
        status = new TextView(this);
        try {
            note = LocalNoteKt.openLocalNote(getFilesDir().toPath());
        } catch (Exception failure) {
            form.addView(status);
            status.setText(failure.getMessage());
            return;
        }
        render();

        EditText from = field(form, "Позиция / начало", InputType.TYPE_CLASS_NUMBER, "0");
        EditText until = field(form, "Конец удаления", InputType.TYPE_CLASS_NUMBER, "0");
        EditText text = field(form, "Текст для вставки", InputType.TYPE_CLASS_TEXT, "");
        button(form, "Вставить", () -> change(() -> note.insert(number(from), text.getText().toString())));
        button(form, "Удалить", () -> change(() -> note.remove(number(from), number(until))));
        EditText url = field(form, "URL обмена", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI,
            "http://10.0.2.2:8080/note");
        Button sync = button(form, "Синхронизировать", () -> { });
        sync.setOnClickListener(view -> {
            String snapshot = note.snapshot();
            String endpoint = url.getText().toString();
            sync.setEnabled(false);
            network.execute(() -> {
                try {
                    String remote = LocalNoteKt.exchangeNote(endpoint, snapshot);
                    runOnUiThread(() -> finishSync(sync, () -> note.receive(remote)));
                } catch (Exception failure) {
                    runOnUiThread(() -> {
                        if (isDestroyed()) return;
                        status.setText(failure.getMessage());
                        sync.setEnabled(true);
                    });
                }
            });
        });
        form.addView(status);
    }

    private void finishSync(Button sync, Runnable merge) {
        if (isDestroyed()) return;
        change(merge);
        sync.setEnabled(true);
    }

    private EditText field(LinearLayout parent, String hint, int inputType, String initial) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setInputType(inputType);
        field.setText(initial);
        parent.addView(field);
        return field;
    }

    private Button button(LinearLayout parent, String label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(view -> action.run());
        parent.addView(button);
        return button;
    }

    private static int number(EditText field) {
        return Integer.parseInt(field.getText().toString());
    }

    private void change(Runnable edit) {
        try {
            edit.run();
            render();
        } catch (Exception failure) {
            status.setText(failure.getMessage());
        }
    }

    private void render() {
        content.setText(note.read());
        status.setText("");
    }

    @Override
    protected void onDestroy() {
        network.shutdown();
        super.onDestroy();
    }
}
