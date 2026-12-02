package agent

import (
	"encoding/binary"
	"io"
)

// checkZIPDirectory bounds the allocation zip.NewReader can make before it
// exposes the entries. Import sizes fit in a single non-ZIP64 archive.
func checkZIPDirectory(file io.ReaderAt, size int64) error {
	const endSize, headerSize = 22, 46
	const endSignature, headerSignature = 0x06054b50, 0x02014b50
	if size < endSize {
		return errInvalidWorldUpload
	}
	tail := make([]byte, min(size, 65535+endSize))
	start := size - int64(len(tail))
	if _, err := file.ReadAt(tail, start); err != nil {
		return err
	}
	for i := len(tail) - endSize; i >= 0; i-- {
		end := tail[i:]
		if binary.LittleEndian.Uint32(end) != endSignature {
			continue
		}
		comment := int(binary.LittleEndian.Uint16(end[20:]))
		if comment+endSize != len(end) {
			// archive/zip may try this more permissive marker instead.
			if comment+endSize <= len(end) {
				return errInvalidWorldUpload
			}
			continue
		}
		onDisk := int(binary.LittleEndian.Uint16(end[8:]))
		count := int(binary.LittleEndian.Uint16(end[10:]))
		length := int64(binary.LittleEndian.Uint32(end[12:]))
		offset := int64(binary.LittleEndian.Uint32(end[16:]))
		if binary.LittleEndian.Uint32(end[4:]) != 0 || onDisk != count || count == 0 || count > maxImportEntries ||
			length < int64(count)*headerSize || length > 8<<20 || offset+length != start+int64(i) {
			return errInvalidWorldUpload
		}
		stop := offset + length
		var header [headerSize]byte
		for range count {
			if offset+headerSize > stop {
				return errInvalidWorldUpload
			}
			if _, err := file.ReadAt(header[:], offset); err != nil {
				return err
			}
			if binary.LittleEndian.Uint32(header[:]) != headerSignature {
				return errInvalidWorldUpload
			}
			offset += headerSize + int64(binary.LittleEndian.Uint16(header[28:])) +
				int64(binary.LittleEndian.Uint16(header[30:])) + int64(binary.LittleEndian.Uint16(header[32:]))
		}
		if offset != stop {
			return errInvalidWorldUpload
		}
		return nil
	}
	return errInvalidWorldUpload
}
