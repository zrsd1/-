package com.example.screenassistant;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (16 * getResources().getDisplayMetrics().density);
        layout.setPadding(padding, padding, padding, padding);

        EditText question = new EditText(this);
        question.setHint("Ваш вопрос");
        layout.addView(question, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        Button analyze = new Button(this);
        analyze.setText("Анализ");
        layout.addView(analyze, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        Button live = new Button(this);
        live.setText("Live");
        layout.addView(live, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView answer = new TextView(this);
        answer.setText("Ответ появится здесь");
        layout.addView(answer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        analyze.setOnClickListener(v -> Toast.makeText(this,
                "Анализ экрана будет доступен после настройки", Toast.LENGTH_SHORT).show());
        live.setOnClickListener(v -> Toast.makeText(this,
                "Live работает только при открытом приложении", Toast.LENGTH_SHORT).show());

        setContentView(layout);
    }
}
