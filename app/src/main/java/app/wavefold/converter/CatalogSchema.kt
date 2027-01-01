package app.wavefold.converter

/** Split the app-owned catalog DDL into individual SQLite statements. A semicolon
 * in a comment or quoted literal is not a statement boundary. The schema contains
 * no trigger bodies or procedural SQL. Parse everything before making any writes. */
internal object CatalogSchema {
    fun statements(script:String):List<String> {
        val sql=ArrayList<String>()
        val statement=StringBuilder()
        var index=0
        var quote:Char?=null
        while(index<script.length){
            val c=script[index]
            val next=script.getOrNull(index+1)
            if(quote!=null){
                statement.append(c)
                if(c==quote){
                    if(c!=']' && next==c){statement.append(next);index++}
                    else quote=null
                }
            }else when {
                c=='-' && next=='-'->{
                    index+=2
                    while(index<script.length && script[index]!='\n' && script[index]!='\r')index++
                    statement.append('\n');continue
                }
                c=='/' && next=='*'->{
                    val end=script.indexOf("*/",index+2)
                    require(end>=0){"Unterminated SQL comment"}
                    statement.append(' ');index=end+2;continue
                }
                c=='\'' || c=='"' || c=='`' || c=='['->{quote=if(c=='[')']' else c;statement.append(c)}
                c==';'->{statement.toString().trim().takeIf{it.isNotEmpty()}?.let(sql::add);statement.setLength(0)}
                else->statement.append(c)
            }
            index++
        }
        require(quote==null){"Unterminated SQL literal"}
        statement.toString().trim().takeIf{it.isNotEmpty()}?.let(sql::add)
        return sql
    }
}
