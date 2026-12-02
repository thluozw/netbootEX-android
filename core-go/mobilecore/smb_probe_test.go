package mobilecore

import (
	"encoding/binary"
	"testing"
)

// buildSMB1Probe assembles the multi-protocol negotiate Windows sends before it speaks SMB2.
func buildSMB1Probe(dialects []string) []byte {
	body := make([]byte, 0, 64)
	for _, dialect := range dialects {
		body = append(body, 0x02)
		body = append(body, dialect...)
		body = append(body, 0)
	}
	message := make([]byte, smb1HeaderSize+3+len(body))
	copy(message[0:4], smb1Protocol)
	message[4] = smb1Negotiate
	message[9] = 0x18
	message[10] = 0xc8
	message[11] = 0x53
	binary.LittleEndian.PutUint16(message[26:], 0xfffe) // PID
	binary.LittleEndian.PutUint16(message[smb1HeaderSize+1:], uint16(len(body)))
	copy(message[smb1HeaderSize+3:], body)
	return message
}

func TestSMB1ProbeIsUpgradedToAnSMB2Negotiate(t *testing.T) {
	probe := buildSMB1Probe([]string{"NT LM 0.12", "SMB 2.002", "SMB 2.???"})
	if !isSMB1Probe(probe) {
		t.Fatal("the synthetic frame must be recognised as the smb1 probe")
	}
	frame := smb2NegotiateProbe()
	if frame[0] != 0 {
		t.Fatalf("netbios type = %#x", frame[0])
	}
	if got := int(frame[1])<<16 | int(frame[2])<<8 | int(frame[3]); got != len(frame)-4 {
		t.Fatalf("netbios length = %d, frame carries %d", got, len(frame)-4)
	}
	message := frame[4:]
	if string(message[0:4]) != smb2Protocol {
		t.Fatalf("protocol = %x", message[0:4])
	}
	if binary.LittleEndian.Uint16(message[4:]) != smb2HeaderSize {
		t.Fatalf("header structure size = %d", binary.LittleEndian.Uint16(message[4:]))
	}
	if binary.LittleEndian.Uint16(message[12:]) != smb2CommandNegotiate {
		t.Fatalf("command = %#x", binary.LittleEndian.Uint16(message[12:]))
	}
	body := message[smb2HeaderSize:]
	if binary.LittleEndian.Uint16(body[0:]) != smb2BodySize {
		t.Fatalf("body structure size = %d", binary.LittleEndian.Uint16(body[0:]))
	}
	if binary.LittleEndian.Uint16(body[2:]) != 1 {
		t.Fatalf("dialect count = %d", binary.LittleEndian.Uint16(body[2:]))
	}
	if binary.LittleEndian.Uint16(body[smb2BodySize:]) != smb2DialectOffer {
		t.Fatalf("dialect = %#x, want the offered dialect", binary.LittleEndian.Uint16(body[smb2BodySize:]))
	}
}

func TestSMB2NegotiateIsForwardedUntouched(t *testing.T) {
	message := make([]byte, smb2HeaderSize)
	copy(message[0:4], smb2Protocol)
	if isSMB1Probe(message) {
		t.Fatal("an SMB2 negotiate must not be treated as the smb1 probe")
	}
}
