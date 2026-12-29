package workload

import (
	"fmt"
	"math/big"
	"math/rand"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"
)

// Generator은 미리보기와 실제 실행이 공유하는 결정적 입력 생성기이다.
type Generator struct {
	Schema  Schema
	Spec    Spec
	RunID   string
	Columns []Column
	rules   map[string]Rule
	fks     map[string]FKRule
	SQL     string
}

// Validate는 서버와 동일한 실행 상한을 검증한다.
func (o Options) Validate() error {
	if o.Concurrency < 1 || o.Concurrency > 32 || o.TPS < 1 || o.TPS > 5000 || o.DurationSeconds < 1 || o.DurationSeconds > 300 || o.RowsPerTransaction < 1 || o.RowsPerTransaction > 100 {
		return fmt.Errorf("workload limits exceeded")
	}
	return nil
}

// NewGenerator는 모든 입력 규칙의 양 끝값과 메타데이터 일치를 검증한다.
func NewGenerator(s Schema, spec Spec, id string) (*Generator, error) {
	if err := spec.Options.Validate(); err != nil {
		return nil, err
	}
	if len(s.BlockedReasons) > 0 {
		return nil, fmt.Errorf("schema blocked")
	}
	if s.DatabaseName != spec.DatabaseName || s.TableName != spec.TableName {
		return nil, fmt.Errorf("schema target mismatch")
	}
	if spec.Fingerprint != "" && spec.Fingerprint != s.Fingerprint {
		return nil, fmt.Errorf("schema drift")
	}
	g := &Generator{Schema: s, Spec: spec, RunID: id, rules: map[string]Rule{}, fks: map[string]FKRule{}}
	known := map[string]Column{}
	for _, c := range s.Columns {
		known[c.Name] = c
	}
	for _, r := range spec.Rules {
		c, ok := known[r.Column]
		if !ok {
			return nil, fmt.Errorf("unknown column")
		}
		if _, ok = g.rules[r.Column]; ok {
			return nil, fmt.Errorf("duplicate rule")
		}
		if generated(c) {
			if r.Kind != "DEFAULT" {
				return nil, fmt.Errorf("generated column")
			}
			continue
		}
		if r.NullPercent < 0 || r.NullPercent > 100 || (!c.Nullable && r.NullPercent > 0) {
			return nil, fmt.Errorf("invalid null ratio")
		}
		g.rules[r.Column] = r
	}
	fkColumns := map[string]bool{}
	for _, f := range spec.ForeignKeyRules {
		if _, ok := g.fks[f.Constraint]; ok {
			return nil, fmt.Errorf("duplicate FK rule")
		}
		g.fks[f.Constraint] = f
	}
	for _, f := range s.ForeignKeys {
		r, ok := g.fks[f.Name]
		if !ok || len(r.Tuples) == 0 {
			return nil, fmt.Errorf("explicit FK tuples required")
		}
		for _, tuple := range r.Tuples {
			if len(tuple) != len(f.Columns) {
				return nil, fmt.Errorf("FK tuple width")
			}
			for i, v := range tuple {
				if err := validateValue(known[f.Columns[i]], v); err != nil {
					return nil, err
				}
			}
		}
		for _, c := range f.Columns {
			if fkColumns[c] {
				return nil, fmt.Errorf("overlapping FK unsupported")
			}
			if _, ok := g.rules[c]; ok {
				return nil, fmt.Errorf("FK column must use tuple rule")
			}
			fkColumns[c] = true
		}
	}
	if len(g.fks) != len(s.ForeignKeys) {
		return nil, fmt.Errorf("unknown FK constraint")
	}
	for _, c := range s.Columns {
		if generated(c) {
			continue
		}
		r, ok := g.rules[c.Name]
		if fkColumns[c.Name] {
			g.Columns = append(g.Columns, c)
			continue
		}
		if !ok || r.Kind == "DEFAULT" {
			if c.DefaultValue == nil && !c.Nullable {
				return nil, fmt.Errorf("required column rule missing")
			}
			continue
		}
		g.Columns = append(g.Columns, c)
	}
	cols := []string{}
	marks := []string{}
	for _, c := range g.Columns {
		cols = append(cols, quote(c.Name))
		marks = append(marks, "?")
	}
	g.SQL = "INSERT INTO " + quote(s.DatabaseName) + "." + quote(s.TableName) + " (" + strings.Join(cols, ",") + ") VALUES (" + strings.Join(marks, ",") + ")"
	// 모든 예상 순번에서 범위 끝값도 검증하여 실행 중 값 넘침을 차단한다.
	maxRow := int64(spec.Options.TPS)*int64(spec.Options.DurationSeconds)*int64(spec.Options.RowsPerTransaction) - 1
	for _, n := range []int64{0, maxRow} {
		for _, c := range g.Columns {
			if r, ok := g.rules[c.Name]; ok {
				r.NullPercent = 0
				v, e := generate(r, c, n, id, rand.New(rand.NewSource(spec.Options.Seed)))
				if e != nil {
					return nil, e
				}
				if e = validateValue(c, v); e != nil {
					return nil, e
				}
			}
		}
		if _, _, err := g.Row(n); err != nil {
			return nil, err
		}
	}
	for _, c := range g.Columns {
		r, ok := g.rules[c.Name]
		if !ok {
			continue
		}
		switch r.Kind {
		case "INTEGER", "DECIMAL":
			for _, v := range []string{r.Min, r.Max} {
				if err := validateValue(c, v); err != nil {
					return nil, err
				}
			}
		case "DATE":
			for _, endpoint := range []string{r.Min, r.Max} {
				v, e := time.Parse(time.RFC3339, endpoint)
				if e != nil || v.Nanosecond() != 0 {
					return nil, fmt.Errorf("invalid date endpoint")
				}
				formatted := v.UTC().Format("2006-01-02 15:04:05")
				if c.DataType == "date" {
					formatted = v.UTC().Format("2006-01-02")
				}
				if e = validateValue(c, formatted); e != nil {
					return nil, e
				}
			}
		case "CHOICE":
			for _, v := range r.Values {
				if err := validateValue(c, v); err != nil {
					return nil, err
				}
			}
		}
	}
	return g, nil
}
func generated(c Column) bool {
	return strings.Contains(strings.ToLower(c.Extra), "auto_increment") || (strings.Contains(strings.ToLower(c.Extra), "virtual generated") || strings.Contains(strings.ToLower(c.Extra), "stored generated"))
}

// Row는 스케줄 순서와 무관하게 seed와 행 순번으로 바인딩 값을 생성한다.
func (g *Generator) Row(n int64) ([]any, map[string]any, error) {
	rng := rand.New(rand.NewSource(g.Spec.Options.Seed + n*6364136223846793005))
	values := map[string]any{}
	for _, f := range g.Schema.ForeignKeys {
		r := g.fks[f.Name]
		t := r.Tuples[rng.Intn(len(r.Tuples))]
		for i, c := range f.Columns {
			values[c] = t[i]
		}
	}
	args := []any{}
	for _, c := range g.Columns {
		v, ok := values[c.Name]
		if !ok {
			var err error
			v, err = generate(g.rules[c.Name], c, n, g.RunID, rng)
			if err != nil {
				return nil, nil, err
			}
			values[c.Name] = v
		}
		if err := validateValue(c, v); err != nil {
			return nil, nil, err
		}
		args = append(args, v)
	}
	return args, values, nil
}
func generate(r Rule, c Column, n int64, id string, rng *rand.Rand) (any, error) {
	if r.NullPercent > 0 && rng.Intn(100) < r.NullPercent {
		return nil, nil
	}
	switch r.Kind {
	case "NULL":
		return nil, nil
	case "CONSTANT":
		return r.Value, nil
	case "CHOICE":
		if len(r.Values) == 0 {
			return nil, fmt.Errorf("empty choices")
		}
		return r.Values[rng.Intn(len(r.Values))], nil
	case "SEQUENCE":
		a, ok := new(big.Int).SetString(r.Start, 10)
		b, ok2 := new(big.Int).SetString(r.Step, 10)
		if !ok || !ok2 {
			return nil, fmt.Errorf("invalid sequence")
		}
		return a.Add(a, b.Mul(b, big.NewInt(n))).String(), nil
	case "INTEGER", "DECIMAL":
		scale := int64(0)
		if r.Kind == "DECIMAL" && c.Scale != nil {
			scale = *c.Scale
		}
		a, err := scaled(r.Min, scale)
		if err != nil {
			return nil, err
		}
		b, err := scaled(r.Max, scale)
		if err != nil || a.Cmp(b) > 0 {
			return nil, fmt.Errorf("invalid range")
		}
		width := new(big.Int).Add(new(big.Int).Sub(b, a), big.NewInt(1))
		v := new(big.Int).Rand(rng, width)
		v.Add(v, a)
		return unscaled(v, scale), nil
	case "TEMPLATE":
		return strings.NewReplacer("{runId}", id, "{sequence}", fmt.Sprint(n)).Replace(r.Template), nil
	case "UUID":
		b := make([]byte, 16)
		rng.Read(b)
		b[6] = (b[6] & 15) | 64
		b[8] = (b[8] & 63) | 128
		return fmt.Sprintf("%x-%x-%x-%x-%x", b[:4], b[4:6], b[6:8], b[8:10], b[10:]), nil
	case "DATE":
		a, e := time.Parse(time.RFC3339, r.Min)
		b, e2 := time.Parse(time.RFC3339, r.Max)
		if e != nil || e2 != nil || a.After(b) || b.Sub(a) > 100*365*24*time.Hour {
			return nil, fmt.Errorf("invalid date range")
		}
		v := a.Add(time.Duration(rng.Int63n(int64(b.Sub(a)/time.Second)+1)) * time.Second).UTC()
		if c.DataType == "date" {
			return v.Format("2006-01-02"), nil
		}
		return v.Format("2006-01-02 15:04:05"), nil
	default:
		return nil, fmt.Errorf("unsupported rule")
	}
}

var decimalLiteral = regexp.MustCompile(`^[+-]?[0-9]+(?:\.[0-9]+)?$`)

func scaled(v string, scale int64) (*big.Int, error) {
	if !decimalLiteral.MatchString(v) {
		return nil, fmt.Errorf("invalid decimal literal")
	}
	if scale < 0 || scale > 65 {
		return nil, fmt.Errorf("invalid scale")
	}
	r, ok := new(big.Rat).SetString(v)
	if !ok {
		return nil, fmt.Errorf("invalid decimal")
	}
	r.Mul(r, new(big.Rat).SetInt(new(big.Int).Exp(big.NewInt(10), big.NewInt(scale), nil)))
	if !r.IsInt() {
		return nil, fmt.Errorf("decimal scale exceeded")
	}
	return new(big.Int).Set(r.Num()), nil
}
func unscaled(v *big.Int, scale int64) string {
	if scale == 0 {
		return v.String()
	}
	sign := ""
	s := v.String()
	if strings.HasPrefix(s, "-") {
		sign = "-"
		s = s[1:]
	}
	for len(s) <= int(scale) {
		s = "0" + s
	}
	return sign + s[:len(s)-int(scale)] + "." + s[len(s)-int(scale):]
}
func validateValue(c Column, v any) error {
	if v == nil {
		if !c.Nullable {
			return fmt.Errorf("NULL not allowed")
		}
		return nil
	}
	s := fmt.Sprint(v)
	switch c.DataType {
	case "tinyint", "smallint", "mediumint", "int", "bigint":
		bits := map[string]uint{"tinyint": 8, "smallint": 16, "mediumint": 24, "int": 32, "bigint": 64}[c.DataType]
		n, ok := new(big.Int).SetString(s, 10)
		if !ok {
			return fmt.Errorf("invalid integer")
		}
		unsigned := strings.Contains(c.ColumnType, "unsigned")
		min := big.NewInt(0)
		max := new(big.Int).Lsh(big.NewInt(1), bits)
		if !unsigned {
			max.Rsh(max, 1)
			min.Neg(new(big.Int).Set(max))
		}
		max.Sub(max, big.NewInt(1))
		if n.Cmp(min) < 0 || n.Cmp(max) > 0 {
			return fmt.Errorf("integer range exceeded")
		}
	case "decimal":
		if c.Scale == nil || c.Precision == nil {
			return fmt.Errorf("decimal metadata missing")
		}
		n, err := scaled(s, *c.Scale)
		if err != nil {
			return err
		}
		if new(big.Int).Abs(new(big.Int).Set(n)).Cmp(new(big.Int).Exp(big.NewInt(10), big.NewInt(*c.Precision), nil)) >= 0 {
			return fmt.Errorf("decimal precision exceeded")
		}
		if strings.Contains(c.ColumnType, "unsigned") && n.Sign() < 0 {
			return fmt.Errorf("negative unsigned decimal")
		}
	case "char", "varchar", "text", "tinytext", "mediumtext", "longtext":
		if c.MaxLength != nil && int64(utf8.RuneCountInString(s)) > *c.MaxLength {
			return fmt.Errorf("string length exceeded")
		}
	case "date":
		if v, err := time.Parse("2006-01-02", s); err != nil || v.Year() < 1000 || v.Year() > 9999 {
			return fmt.Errorf("invalid date")
		}
	case "datetime", "timestamp":
		v, err := time.Parse("2006-01-02 15:04:05", s)
		if err != nil || v.Year() < 1000 || v.Year() > 9999 || v.Nanosecond() != 0 {
			return fmt.Errorf("invalid datetime")
		}
		if c.DataType == "timestamp" && (v.Unix() < 1 || v.Unix() > 2147483647) {
			return fmt.Errorf("timestamp outside MySQL UTC range")
		}
	default:
		return fmt.Errorf("unsupported column type")
	}
	return nil
}
