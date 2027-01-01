package app.wavefold.converter

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class CatalogSchemaTest {
    @Test fun semicolonsInCommentsDoNotCreateInvalidSql(){
        val sql="""
            -- A comment; never an SQL statement.
            CREATE TABLE a (x TEXT); -- trailing; comment
            /* multi-line; comment */ INSERT INTO a VALUES ('it''s; not -- a comment');
            CREATE TABLE "quoted; name" ([x; y] TEXT, `z; w` TEXT);
            -- final; comment
        """.trimIndent()
        assertEquals(listOf("CREATE TABLE a (x TEXT)","INSERT INTO a VALUES ('it''s; not -- a comment')","CREATE TABLE \"quoted; name\" ([x; y] TEXT, `z; w` TEXT)"),CatalogSchema.statements(sql))
    }
    @Test fun actualPackagedCatalogInitializesWithoutInvalidStatements(){
        val file=listOf(File("src/main/assets/destination-index.sql"),File("app/src/main/assets/destination-index.sql")).firstOrNull{it.isFile}
            ?:error("Missing catalog asset")
        val source=file.readText()
        val statements=CatalogSchema.statements(source)
        // The CI's SQLite smoke test executes the same simple DDL statement sequence.
        val expected=source.lineSequence().filterNot{it.trimStart().startsWith("--")}.joinToString("\n")
            .split(';').map(String::trim).filter(String::isNotEmpty)
        assertEquals(expected,statements)
        assertEquals(24,statements.size)
        assertTrue(statements.all{it.startsWith("CREATE ") || it.startsWith("INSERT ") || it.startsWith("DROP ")})
        assertEquals(1,statements.count{it.startsWith("CREATE TABLE IF NOT EXISTS verified_content (")})
        assertEquals(1,statements.count{it.startsWith("CREATE INDEX IF NOT EXISTS verified_content_touched ")})
    }
    @Test fun malformedSchemaFailsBeforeAnyWrites(){
        for(sql in listOf("CREATE TABLE a(x); /* unfinished","INSERT INTO a VALUES ('unfinished")){
            try{CatalogSchema.statements(sql);fail("Expected malformed SQL rejection")}
            catch(_:IllegalArgumentException){}
        }
    }
}
