import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 把笔记导出成 JSON 数组，给下游系统导入。 */
public final class NoteExporter {

    public record Note(int id, String title, String body) {
    }

    private NoteExporter() {
    }

    public static String export(List<Note> notes) {
        List<Object> rows = new ArrayList<>();
        for (Note note : notes) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", note.id());
            row.put("title", note.title());
            row.put("body", note.body());
            rows.add(row);
        }
        return JsonWriter.write(rows);
    }
}
