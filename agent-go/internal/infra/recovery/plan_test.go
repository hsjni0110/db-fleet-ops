package recovery

import (
	"fmt"
	"strings"
	"testing"
)

func event(start int, table, action string, stamp int64) string {
	return fmt.Sprintf("# at %d\n# Anonymous_GTID transaction_length=100\n# original_commit_timestamp=%d\n### %s `inventory`.`%s`\n### SET\n###   @1=7 /* INT */\nCOMMIT/*!*/;\n", start, stamp, action, table)
}
func TestPlanUsesArbitraryTablesAndCommittedTime(t *testing.T) {
	input := PlanInput{Schema: "inventory", Purpose: "INSPECT", At: "2026-12-06T00:00:01Z", Tables: map[string]int64{"stock": 10, "shipment": 0}, Logs: []DecodedLog{{"binlog.1", event(4, "stock", "INSERT INTO", 1796515200000000) + event(104, "shipment", "INSERT INTO", 1796515202000000), 4, 204}}}
	p, err := Plan(input)
	if err != nil {
		t.Fatal(err)
	}
	expected := p["expectations"].(map[string]string)
	if expected["rows:stock"] != "11" || expected["rows:shipment"] != "0" {
		t.Fatal(expected)
	}
	if len(p["ranges"].([]LogRange)) != 1 {
		t.Fatal(p)
	}
}
func TestExcludedTransactionDependenciesRequireReview(t *testing.T) {
	text := event(4, "stock", "UPDATE", 1796515200000000) + event(104, "stock", "UPDATE", 1796515201000000)
	p, err := Plan(PlanInput{Schema: "inventory", Purpose: "RESUME_SERVICE", At: "2026-12-06T00:00:02Z", Tables: map[string]int64{"stock": 10}, Excluded: []string{"binlog.1:4"}, Logs: []DecodedLog{{"binlog.1", text, 4, 204}}})
	if err != nil {
		t.Fatal(err)
	}
	if len(p["blockers"].([]string)) == 0 {
		t.Fatal("dependency accepted")
	}
}
func TestNoTransactionsAfterBackupIsValid(t *testing.T) {
	p, err := Plan(PlanInput{Schema: "any_schema", Purpose: "INSPECT", At: "2026-12-06T00:00:00Z", Tables: map[string]int64{"any_table": 2}})
	if err != nil {
		t.Fatal(err)
	}
	if p["expectations"].(map[string]string)["rows:any_table"] != "2" {
		t.Fatal(p)
	}
}
func TestIncompleteTransactionIsRejected(t *testing.T) {
	_, err := Plan(PlanInput{Schema: "inventory", Purpose: "INSPECT", At: "2026-12-06T00:00:00Z", Tables: map[string]int64{"stock": 1}, Logs: []DecodedLog{{"binlog.1", strings.ReplaceAll(event(4, "stock", "UPDATE", 1796515200000000), "COMMIT/*!*/;", ""), 4, 104}}})
	if err == nil {
		t.Fatal("incomplete transaction accepted")
	}
}

func TestDDLWithoutRepeatedUseOrWithQualifiedNameIsBlocked(t *testing.T) {
	for _, text := range []string{
		strings.Replace(event(4, "stock", "UPDATE", 1796515200000000), "### UPDATE", "use `inventory`/*!*/;\n### UPDATE", 1) + "# at 104\n# Anonymous_GTID transaction_length=100\n# original_commit_timestamp=1796515201000000\nALTER TABLE stock ADD COLUMN note INT;\n",
		"# at 4\n# Anonymous_GTID transaction_length=100\n# original_commit_timestamp=1796515200000000\nuse `another_db`/*!*/;\nALTER TABLE inventory.stock ADD COLUMN note INT;\n",
	} {
		p, err := Plan(PlanInput{Schema: "inventory", Purpose: "INSPECT", At: "2026-12-06T00:00:02Z", Tables: map[string]int64{"stock": 10}, Logs: []DecodedLog{{"binlog.1", text, 4, 204}}})
		if err != nil {
			t.Fatal(err)
		}
		if len(p["blockers"].([]string)) == 0 {
			t.Fatal("DDL omitted without blocking")
		}
	}
}
func TestExcludedTransactionCanHaveCrossTableBusinessDependency(t *testing.T) {
	text := event(4, "payment", "INSERT INTO", 1796515200000000) + event(104, "orders", "UPDATE", 1796515201000000)
	p, err := Plan(PlanInput{Schema: "inventory", Purpose: "INSPECT", At: "2026-12-06T00:00:02Z", Tables: map[string]int64{"payment": 0, "orders": 1}, Excluded: []string{"binlog.1:4"}, Logs: []DecodedLog{{"binlog.1", text, 4, 204}}})
	if err != nil {
		t.Fatal(err)
	}
	if len(p["blockers"].([]string)) == 0 {
		t.Fatal("cross-table dependency accepted")
	}
}

func TestUnparsedSourceTransactionsAreBlocked(t *testing.T) {
	for _, statement := range []string{"  ALTER TABLE stock ADD note INT", "/* migration */ ALTER TABLE stock ADD note INT", "/*!80000 ALTER TABLE stock ADD note INT */", "CALL modify_stock()"} {
		text := "# at 4\n# Anonymous_GTID transaction_length=100\n# original_commit_timestamp=1796515200000000\nuse `inventory`/*!*/;\n" + statement + "\n"
		p, err := Plan(PlanInput{Schema: "inventory", Purpose: "INSPECT", At: "2026-12-06T00:00:02Z", Tables: map[string]int64{"stock": 10}, Logs: []DecodedLog{{"binlog.1", text, 4, 104}}})
		if err != nil {
			t.Fatal(err)
		}
		if len(p["blockers"].([]string)) == 0 {
			t.Fatalf("unparsed statement accepted: %s", statement)
		}
	}
}

func TestRuleSQLRejectsSideEffects(t *testing.T) {
	if err := validateRuleQuery("SELECT COUNT(*) FROM orders WHERE total<0"); err != nil {
		t.Fatal(err)
	}
	for _, query := range []string{"DELETE FROM orders", "SELECT COUNT(*) FROM orders; DELETE FROM orders", "SELECT COUNT(*) INTO OUTFILE '/tmp/a' FROM orders", "SELECT COUNT(*) FROM orders WHERE GET_LOCK('a',30)=1"} {
		if validateRuleQuery(query) == nil {
			t.Fatalf("unsafe query accepted: %s", query)
		}
	}
}
