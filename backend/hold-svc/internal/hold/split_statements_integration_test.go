//go:build integration

package hold

import "testing"

func TestIntegration_SplitStatements_IgnoresSemicolonsInComments(t *testing.T) {
	script := "-- one; two\nCREATE INDEX a ON t (c);\n\n-- trailing; note\nDROP INDEX a;\n"

	got := splitStatements(script)
	want := []string{"CREATE INDEX a ON t (c)", "DROP INDEX a"}

	if len(got) != len(want) {
		t.Fatalf("expected %d statements, got %d: %q", len(want), len(got), got)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("statement %d: expected %q, got %q", i, want[i], got[i])
		}
	}
}
