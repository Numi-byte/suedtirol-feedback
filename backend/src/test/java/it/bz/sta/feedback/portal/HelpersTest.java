package it.bz.sta.feedback.portal;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class HelpersTest {
    private final JsonNodeFactory f = JsonNodeFactory.instance;

    @Test
    void csvCellsAreQuotedAndFormulaSafe() {
        assertThat(ExportController.csvCell(f.textNode("a\"b"))).isEqualTo("\"a\"\"b\"");
        assertThat(ExportController.csvCell(f.textNode("=SUM(A1)"))).isEqualTo("\"'=SUM(A1)\"");
        assertThat(ExportController.csvCell(f.textNode(" -1"))).isEqualTo("\"' -1\"");
        assertThat(ExportController.csvCell(f.numberNode(-1))).isEqualTo("\"-1\"");
        assertThat(ExportController.csvCell(f.nullNode())).isEqualTo("\"\"");
        assertThat(ExportController.csvCell(f.booleanNode(true))).isEqualTo("\"true\"");
        assertThat(ExportController.csvLine(List.of(f.textNode("x"), f.nullNode()))).isEqualTo("\"x\",\"\"\r\n");
    }

    @Test
    void searchRequiresEveryTermAndEscapesWildcards() {
        StopSearch.Clause clause = StopSearch.of("  bolzano  50%_ ", "s");
        assertThat(clause.sql()).contains(" and ");
        assertThat(clause.args()).hasSize(2 * StopSearch.COLUMNS.size());
        assertThat(clause.args().get(0)).isEqualTo("%bolzano%");
        assertThat(clause.args().get(StopSearch.COLUMNS.size())).isEqualTo("%50\\%\\_%");
        assertThat(StopSearch.of("   ", "s").sql()).isEqualTo("true");
        assertThat(StopSearch.of("a b c d e f g h i j k l", "s").args()).hasSize(10 * StopSearch.COLUMNS.size());
    }
}
