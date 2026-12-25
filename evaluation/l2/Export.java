import java.io.*;
import java.nio.file.*;
import java.util.*;
import search.indexlogic.*;
import search.query.Query;

class Export {
    public static void main(String[] args) throws Exception {
        Path root = Path.of("evaluation/l2"), out = root.resolve("work/top");
        File dir = new File("index");
        if (!new File(dir, "seg_0/meta.bin").isFile() || new File(dir, ".building").exists())
            throw new IOException("Missing or incomplete index");
        var index = new SegmentedIndex(dir, 250000);
        index.load();
        if (4L + 8L * index.documentCount() != new File(dir, "documents.bin.idx").length())
            throw new IOException("Document count mismatch");
        Files.createDirectories(out);
        var lines = Files.readAllLines(root.resolve("queries.tsv"));
        for (String line : lines.subList(1,lines.size())) {
            var fields = line.split("\t");
            String id = fields[0], text = fields[3];
            Path path = out.resolve(id + ".tsv");
            String header = "qid\trank\tdocid\tbm25\tproximity\tl1_score\tquery\n";
            if (Files.exists(path)) {
                if (!Files.readString(path).startsWith(header) ||
                    !Files.readString(path).stripTrailing().endsWith("\t"+text))
                    throw new IOException("Stale export "+path);
                continue;
            }
            var tokens = Tokenizer.INSTANCE.tokenize(text);
            Query q = new Query.Term(tokens.get(0));
            for (int i=1; i<tokens.size(); i++) q = new Query.Or(q, new Query.Term(tokens.get(i)));
            var hits = index.searchRankedDetailed(q, 100, true);
            var rows = new StringBuilder(header);
            int rank = 0;
            for (var hit : hits) {
                rows.append(String.join("\t", id, ""+(++rank), ""+hit.getDocId(),
                    ""+hit.getBm25Raw(), ""+hit.getProximity(), ""+hit.getFinalScore(), text)).append("\n");
            }
            if (rank==0) throw new IOException("No hits for "+id);
            Path tmp = out.resolve(id+".tmp");
            Files.writeString(tmp, rows);
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE);
            System.out.println(id+" "+rank);
        }
    }
}
