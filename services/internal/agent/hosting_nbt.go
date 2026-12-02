package agent

import (
	"encoding/binary"
	"io"
)

const (
	nbtCompound = 10
	maxNBTDepth = 64
	maxNBTTags  = 500_000
)

// checkLevelNBT verifies the bounded level.dat structure before passing the
// file to Minecraft's NBT parser. NBT's signed lengths must fit in its payload.
func checkLevelNBT(raw []byte) error {
	p := nbtReader{raw: raw, budget: maxNBTTags}
	if p.uint(1) != nbtCompound {
		return errInvalidWorldUpload
	}
	p.string()
	p.tags(0)
	if p.invalid || len(p.raw) != 0 || !p.hasData {
		return errInvalidWorldUpload
	}
	return nil
}

type nbtReader struct {
	raw     []byte
	budget  int
	invalid bool
	hasData bool
}

func (p *nbtReader) take(size int) []byte {
	if p.invalid || size < 0 || size > len(p.raw) {
		p.invalid = true
		return nil
	}
	value := p.raw[:size]
	p.raw = p.raw[size:]
	return value
}

func (p *nbtReader) uint(size int) int {
	value := p.take(size)
	if value == nil {
		return 0
	}
	switch size {
	case 1:
		return int(value[0])
	case 2:
		return int(binary.BigEndian.Uint16(value))
	default:
		return int(binary.BigEndian.Uint32(value))
	}
}

func (p *nbtReader) string() string {
	return string(p.take(p.uint(2)))
}

func (p *nbtReader) tags(depth int) {
	for !p.invalid {
		tag := p.uint(1)
		if tag == 0 {
			return
		}
		name := p.string()
		if depth == 0 && name == "Data" {
			if tag != nbtCompound || p.hasData {
				p.invalid = true
				return
			}
			p.hasData = true
		}
		p.value(tag, depth+1)
	}
}

func (p *nbtReader) value(tag, depth int) {
	p.budget--
	if depth > maxNBTDepth || p.budget < 0 {
		p.invalid = true
		return
	}
	switch tag {
	case 1, 2:
		p.take(tag)
	case 3, 5:
		p.take(4)
	case 4, 6:
		p.take(8)
	case 7:
		p.array(1)
	case 8:
		p.take(p.uint(2))
	case 9:
		element, count := p.uint(1), p.uint(4)
		if count > p.budget || element > 12 || (count > 0 && element == 0) {
			p.invalid = true
			return
		}
		for range count {
			p.value(element, depth+1)
			if p.invalid {
				return
			}
		}
	case nbtCompound:
		p.tags(depth)
	case 11:
		p.array(4)
	case 12:
		p.array(8)
	default:
		p.invalid = true
	}
}

func (p *nbtReader) array(width int) {
	length := p.uint(4)
	if length > len(p.raw)/width {
		p.invalid = true
		return
	}
	p.take(length * width)
}

func readLevelNBT(input io.Reader) error {
	data, err := io.ReadAll(io.LimitReader(input, maxNBTBytes+1))
	if err != nil || len(data) > maxNBTBytes {
		return errInvalidWorldUpload
	}
	return checkLevelNBT(data)
}
