package domain

import (
	"sort"
	"strconv"
	"strings"

	"github.com/google/uuid"
)

// PickTask is one stop on the picker's walk: go to Location, take Quantity of ProductID.
type PickTask struct {
	ProductID uuid.UUID
	Location  string
	Quantity  int
}

// PickList returns what is still to pick, in walking order, so the picker crosses the
// store once instead of zig-zagging. Picking time per order is the dark store's key number.
func (o *Order) PickList() []PickTask {
	tasks := make([]PickTask, 0, len(o.Lines))
	for _, l := range o.Lines {
		if r := l.Remaining(); r > 0 {
			tasks = append(tasks, PickTask{ProductID: l.ProductID, Location: l.Location, Quantity: r})
		}
	}
	sort.SliceStable(tasks, func(i, j int) bool { return WalkBefore(tasks[i].Location, tasks[j].Location) })
	return tasks
}

// slot is a parsed shelf location "AISLE-BAY-LEVEL", e.g. "B-04-2".
type slot struct {
	aisle      string
	bay, level int
}

func parseSlot(loc string) (slot, bool) {
	parts := strings.Split(strings.ToUpper(strings.TrimSpace(loc)), "-")
	if len(parts) != 3 || parts[0] == "" {
		return slot{}, false
	}
	bay, err1 := strconv.Atoi(parts[1])
	level, err2 := strconv.Atoi(parts[2])
	if err1 != nil || err2 != nil {
		return slot{}, false
	}
	return slot{aisle: parts[0], bay: bay, level: level}, true
}

// WalkBefore reports whether location a comes before b on the picker's route.
//
// The route is a "snake": walk up aisle A (bays 1, 2, 3 ...), come back down aisle B
// (bays ... 3, 2, 1), up aisle C, and so on. Unknown or badly written locations go last,
// so a data mistake never hides an item.
func WalkBefore(a, b string) bool {
	sa, okA := parseSlot(a)
	sb, okB := parseSlot(b)
	switch {
	case okA && !okB:
		return true
	case !okA && okB:
		return false
	case !okA && !okB:
		return a < b
	}
	if sa.aisle != sb.aisle {
		if len(sa.aisle) != len(sb.aisle) { // "B" before "AA"
			return len(sa.aisle) < len(sb.aisle)
		}
		return sa.aisle < sb.aisle
	}
	if sa.bay != sb.bay {
		if aisleIndex(sa.aisle)%2 == 0 { // A, C, E ... walk up
			return sa.bay < sb.bay
		}
		return sa.bay > sb.bay // B, D, F ... walk back down
	}
	return sa.level < sb.level
}

// aisleIndex turns "A".."Z","AA".. into 0, 1, 2 ... like spreadsheet columns.
func aisleIndex(aisle string) int {
	n := 0
	for _, r := range aisle {
		n = n*26 + int(r-'A'+1)
	}
	return n - 1
}
