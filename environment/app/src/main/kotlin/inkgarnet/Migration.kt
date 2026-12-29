package inkgarnet

import com.fasterxml.jackson.databind.JsonNode

object Migration {
    fun run(cfg: Config, db: Db, command: String, args: JsonNode): Pair<Int, String> =
        Pair(501, "{\"error\":{\"code\":\"not_implemented\",\"message\":\"migration is not implemented in the starter skeleton\"}}")
}
