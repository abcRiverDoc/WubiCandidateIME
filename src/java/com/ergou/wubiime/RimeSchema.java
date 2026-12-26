package com.ergou.wubiime;

import android.database.sqlite.SQLiteDatabase;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Minimal Rime / Weasel (小狼毫) schema reader.
 *
 * Ported from weasel-custom-src DictEditor.cpp:
 *   ParseYamlList / ParseDictionaryNames / ParseImportTables / CollectChain
 *   ParseColumns / ParseEntryLine / NormalizeListItem / StripInlineComment
 *
 * Supported input is exactly the user's Rime folder:
 *   <dir>/xxx.schema.yaml          -> translator.dictionary
 *   <dir>/xxx.dict.yaml            -> header (columns, import_tables) + entries
 *   <dir>/xxx.extended.dict.yaml   -> reached through import_tables
 *
 * No external YAML library: Rime headers only use scalars and "- item" lists,
 * occasionally inline flow mappings like {schema: wubi98_ci}.
 */
public class RimeSchema {

    public static class Header {
        public String name = "";
        public List<String> columns = new ArrayList<String>();
        public List<String> importTables = new ArrayList<String>();
        public int bodyStart = 0;      // first line index after "..."
        public boolean sawEndMarker = false;
    }

    public static class Report {
        public int entries = 0;
        public int chars = 0;
        public List<String> files = new ArrayList<String>();
        public List<String> missing = new ArrayList<String>();
        public String schemaId = "";
    }

    // ------------------------------------------------------------------
    // tiny YAML helpers
    // ------------------------------------------------------------------

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static List<String> readLines(File f) {
        List<String> out = new ArrayList<String>();
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String line;
            boolean first = true;
            while ((line = br.readLine()) != null) {
                if (first) {
                    first = false;
                    if (line.length() > 0 && line.charAt(0) == '\uFEFF') line = line.substring(1);
                }
                if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
                out.add(line);
            }
        } catch (Exception ignored) {
        } finally {
            if (br != null) try { br.close(); } catch (Exception ignored) {}
        }
        return out;
    }

    /** v4.1.12: read a UTF-8 file into one String; null when unreadable. */
    private static String readText(File f) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception ignored) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
        }
    }

    /** v4.1.12: header parsing lives in rust_core/src/rimeschema.rs. */
    private static Header parseHeader(File f) {
        Header h = new Header();
        String text = readText(f);
        if (text == null) return h;
        String[] flat = NativeCore.rimeHeader(text);
        if (flat == null || flat.length < 4) return h;
        try {
            int i = 0;
            h.name = flat[i++];
            h.bodyStart = Integer.parseInt(flat[i++]);
            h.sawEndMarker = "1".equals(flat[i++]);
            int nc = Integer.parseInt(flat[i++]);
            for (int k = 0; k < nc && i < flat.length; k++) h.columns.add(flat[i++]);
            if (i < flat.length) {
                int ni = Integer.parseInt(flat[i++]);
                for (int k = 0; k < ni && i < flat.length; k++) {
                    h.importTables.add(flat[i++]);
                }
            }
        } catch (Exception ignored) {
        }
        return h;
    }

    /**
     * translator/dictionary from a .schema.yaml (weasel ParseDictionaryNames).
     * v4.1.12: parsing lives in rust_core/src/rimeschema.rs (Java fallback
     * removed in v4.1.19).
     */
    public static List<String> schemaDictionaries(File schemaFile) {
        List<String> out = new ArrayList<String>();
        String text = readText(schemaFile);
        if (text == null) return out;
        String[] flat = NativeCore.rimeSchemaDicts(text);
        if (flat == null) return out;
        for (String s : flat) {
            if (s != null) out.add(s);
        }
        return out;
    }

    public static String schemaId(File schemaFile) {
        String text = readText(schemaFile);
        if (text == null) return "";
        String id = NativeCore.rimeSchemaId(text);
        return id == null ? "" : id;
    }

    /** Follow import_tables recursively (weasel CollectChain), tolerate missing files. */
    public static List<File> resolveChain(File dir, List<String> names, List<String> missing) {
        List<File> out = new ArrayList<File>();
        Set<String> seen = new HashSet<String>();
        for (String n : names) collect(n, dir, 0, out, seen, missing);
        return out;
    }

    private static void collect(String name, File dir, int depth,
                                List<File> out, Set<String> seen, List<String> missing) {
        if (depth > 3 || name == null || name.isEmpty()) return;
        File f = new File(dir, name + ".dict.yaml");
        if (!f.isFile()) {
            missing.add(name + ".dict.yaml");
            return;
        }
        String key;
        try { key = f.getCanonicalPath().toLowerCase(); }
        catch (Exception e) { key = f.getAbsolutePath().toLowerCase(); }
        if (!seen.add(key)) return;
        out.add(f);
        Header h = parseHeader(f);
        for (String sub : h.importTables) collect(sub, dir, depth + 1, out, seen, missing);
    }

    /** List all *.schema.yaml in a directory, for the settings picker. */
    public static List<File> findSchemas(File dir) {
        List<File> out = new ArrayList<File>();
        File[] fs = dir.listFiles();
        if (fs == null) return out;
        for (File f : fs) {
            if (f.isFile() && f.getName().endsWith(".schema.yaml")) out.add(f);
        }
        return out;
    }

    // ------------------------------------------------------------------
    // entry parsing
    // ------------------------------------------------------------------

    private static boolean isCodeLike(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')))
                return false;
        }
        return true;
    }

    private static boolean hasNonAscii(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) > 127) return true;
        return false;
    }

    private static String[] splitFields(String line) {
        if (line.indexOf('\t') >= 0) return line.split("\t", -1);
        return trim(line).split("\\s+");
    }

    /**
     * Import a Rime dictionary chain into a private SQLite cache.
     * Returns a Report with counts and any missing files.
     */
    public static Report importInto(List<File> chain, File cacheDb) {
        Report rep = new Report();
        if (cacheDb.exists() && !cacheDb.delete()) { /* ignore */ }
        SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(cacheDb, null);
        try {
            db.execSQL("CREATE TABLE entries(code TEXT NOT NULL, text TEXT NOT NULL, "
                    + "weight INTEGER NOT NULL DEFAULT 0, ord INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE chars(ch TEXT PRIMARY KEY, fullcode TEXT NOT NULL)");
            db.execSQL("CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT)");
            db.beginTransaction();
            int ord = 0;
            java.util.Map<String, Integer> bestChars = new java.util.HashMap<String, Integer>();
            java.util.Map<String, String> charCode = new java.util.HashMap<String, String>();

            for (File f : chain) {
                rep.files.add(f.getName());
                Header h = parseHeader(f);
                List<String> lines = readLines(f);
                List<String> cols = h.columns;
                int textCol = -1, codeCol = -1, weightCol = -1, stemCol = -1;
                boolean declared = !cols.isEmpty();
                if (declared) {
                    textCol = cols.indexOf("text");
                    codeCol = cols.indexOf("code");
                    weightCol = cols.indexOf("weight");
                    stemCol = cols.indexOf("stem");
                }

                for (int i = h.bodyStart; i < lines.size(); i++) {
                    String raw = lines.get(i);
                    String t = trim(raw);
                    if (t.isEmpty() || t.startsWith("#")) continue;
                    String[] p = splitFields(t);
                    if (p.length < 2) continue;

                    int tc = textCol, cc = codeCol;
                    if (!declared && isCodeLike(p[0]) && hasNonAscii(p[1])) {
                        int tmp = tc; tc = (cc >= 0 ? cc : 1); cc = (tmp >= 0 ? tmp : 0);
                        if (tc < 0) tc = 1;
                        if (cc < 0) cc = 0;
                    }
                    if (tc < 0) tc = 0;
                    if (cc < 0) cc = 1;
                    if (tc >= p.length || cc >= p.length) continue;
                    String text = trim(p[tc]);
                    String code = trim(p[cc]).toLowerCase();
                    if (text.isEmpty() || code.isEmpty()) continue;
                    int weight = 0;
                    if (weightCol >= 0 && weightCol < p.length) {
                        try { weight = Integer.parseInt(trim(p[weightCol])); }
                        catch (Exception ignored) {}
                    }
                    db.execSQL("INSERT INTO entries(code,text,weight,ord) VALUES(?,?,?,?)",
                            new Object[]{code, text, weight, ord++});

                    // single char -> full code (stem column, weasel Wubi98StemMap)
                    if (text.length() == 1 && stemCol >= 0 && stemCol < p.length) {
                        String stem = trim(p[stemCol]).toLowerCase();
                        if (stem.matches("[a-z]{2,4}")) {
                            Integer prev = bestChars.get(text);
                            if (prev == null || weight > prev) {
                                bestChars.put(text, weight);
                                charCode.put(text, stem);
                            }
                        }
                    }
                    if (ord % 20000 == 0) {
                        db.setTransactionSuccessful();
                        db.endTransaction();
                        db.beginTransaction();
                    }
                }
            }
            db.setTransactionSuccessful();
            db.endTransaction();

            for (java.util.Map.Entry<String, String> e : charCode.entrySet()) {
                db.execSQL("INSERT OR REPLACE INTO chars(ch,fullcode) VALUES(?,?)",
                        new Object[]{e.getKey(), e.getValue()});
                rep.chars++;
            }
            db.execSQL("CREATE INDEX idx_code ON entries(code)");
            db.execSQL("CREATE INDEX idx_text ON entries(text)");
            db.execSQL("INSERT INTO meta(key,value) VALUES('entries',?)",
                    new Object[]{String.valueOf(ord)});
            db.execSQL("INSERT INTO meta(key,value) VALUES('source','rime-schema')");
            rep.entries = ord;
        } finally {
            db.close();
        }
        return rep;
    }
}
