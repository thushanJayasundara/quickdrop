package domain

import (
	"testing"
	"time"

	"github.com/google/uuid"
)

func TestWalkBefore(t *testing.T) {
	tests := []struct {
		a, b string
		want bool
	}{
		{"A-01-1", "A-02-1", true},  // aisle A: walk up
		{"B-05-1", "B-02-1", true},  // aisle B: walk back down
		{"A-09-1", "B-01-1", true},  // finish A before B
		{"A-03-1", "A-03-2", true},  // same bay: lower shelf first
		{"Z-01-1", "AA-01-1", true}, // Z comes before AA
		{"c-01-1", "B-01-1", false}, // lower case still works
		{"A-01-1", "bad", true},     // unknown locations go last
		{"", "A-01-1", false},
	}
	for _, tc := range tests {
		if got := WalkBefore(tc.a, tc.b); got != tc.want {
			t.Errorf("WalkBefore(%q, %q) = %v, want %v", tc.a, tc.b, got, tc.want)
		}
	}
}

func TestPickListIsInWalkingOrderAndSkipsDoneLines(t *testing.T) {
	eggs, cheese, apples := uuid.New(), uuid.New(), uuid.New()
	o, _ := NewOrder(uuid.New(), uuid.New(), uuid.New(), []Line{
		{ProductID: cheese, Location: "B-01-1", Ordered: 1},
		{ProductID: apples, Location: "", Ordered: 6},
		{ProductID: eggs, Location: "B-07-1", Ordered: 1},
		{ProductID: milk, Location: "A-02-1", Ordered: 3},
		{ProductID: bread, Location: "A-04-2", Ordered: 1},
	}, time.Now())
	_ = o.StartPicking(picker, now)
	_ = o.Pick(picker, milk, 1, now)  // 2 milk left
	_ = o.Pick(picker, bread, 1, now) // bread done, leaves the list

	got := o.PickList()
	want := []PickTask{
		{milk, "A-02-1", 2},
		{eggs, "B-07-1", 1}, // aisle B is walked from the far end
		{cheese, "B-01-1", 1},
		{apples, "", 6}, // no location: last, never lost
	}
	if len(got) != len(want) {
		t.Fatalf("got %d tasks, want %d: %+v", len(got), len(want), got)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Errorf("task %d = %+v, want %+v", i, got[i], want[i])
		}
	}
}
