package mobilecore

import (
	"encoding/binary"
	"errors"
)

// Windows always opens an SMB session with an SMB1 multi-protocol NEGOTIATE that lists the
// dialects it knows. A server that speaks only SMB2 has to turn that probe into an SMB2
// negotiation, the way Samba does in reply_smb20ff(): the probe is replaced by an SMB2
// NEGOTIATE request carrying the "SMB 2.???" dialect, and the resulting SMB2 NEGOTIATE
// response goes back to the client. Answering with an SMB1 packet instead makes Windows give
// up and retry over NetBIOS port 139, which this server does not publish, so the mount fails
// with "the specified network name is no longer available".
const (
	smb1Protocol   = "\xffSMB"
	smb1Negotiate  = 0x72
	smb2Protocol   = "\xfeSMB"
	smb1HeaderSize = 32
	smb2HeaderSize = 64
	smb2BodySize   = 36

	smb2CommandNegotiate = 0x0000
	// The library only knows concrete dialects, so the forged negotiation asks for 3.1.1; it
	// answers with that dialect and Windows continues on the same connection.
	smb2DialectOffer = 0x0302
)

var errNotSMB1Probe = errors.New("not an smb1 negotiate probe")

// isSMB1Probe reports whether a completed NetBIOS frame is the SMB1 negotiate Windows sends
// before it speaks SMB2.
func isSMB1Probe(message []byte) bool {
	return len(message) >= smb1HeaderSize+3 &&
		string(message[0:4]) == smb1Protocol &&
		message[4] == smb1Negotiate
}

// smb2NegotiateProbe builds the SMB2 NEGOTIATE request that replaces the SMB1 probe, so the
// server answers with a real SMB2 negotiate response and Windows upgrades on the same
// connection.
func smb2NegotiateProbe() []byte {
	frame := make([]byte, 4+smb2HeaderSize+smb2BodySize+2)
	message := frame[4:]
	copy(message[0:4], smb2Protocol)
	binary.LittleEndian.PutUint16(message[4:], smb2HeaderSize) // structure size
	binary.LittleEndian.PutUint16(message[6:], 1)              // credit charge
	binary.LittleEndian.PutUint16(message[12:], smb2CommandNegotiate)
	binary.LittleEndian.PutUint16(message[14:], 1) // credits requested

	body := message[smb2HeaderSize:]
	binary.LittleEndian.PutUint16(body[0:], smb2BodySize) // structure size
	binary.LittleEndian.PutUint16(body[2:], 1)            // dialect count
	binary.LittleEndian.PutUint16(body[4:], 1)            // security mode: signing enabled
	binary.LittleEndian.PutUint16(body[smb2BodySize:], smb2DialectOffer)

	length := len(message)
	frame[0] = 0
	frame[1] = byte(length >> 16)
	frame[2] = byte(length >> 8)
	frame[3] = byte(length)
	return frame
}

// smb2NegotiateBlob is the SPNEGO mechList offering NTLMSSP. Without it Windows answers the
// negotiate response with a bare NTLMSSP token, while the server replies with a SPNEGO-wrapped
// challenge; the mismatch makes Windows abandon the session after the first round.
var smb2NegotiateBlob = []byte{
	0x60, 0x1a, 0x06, 0x06, 0x2b, 0x06, 0x01, 0x05, 0x05, 0x02,
	0xa0, 0x10, 0x30, 0x0e, 0x06, 0x0a, 0x2b, 0x06, 0x01, 0x04,
	0x01, 0x82, 0x37, 0x02, 0x02, 0x0a, 0x02, 0x02, 0x00, 0x00,
}

// withNegotiateBlob appends the SPNEGO mechList to an SMB2 NEGOTIATE response and fixes both
// the security buffer fields and the NetBIOS length.
func withNegotiateBlob(frame []byte) ([]byte, error) {
	if len(frame) < 4+smb2HeaderSize+64 {
		return nil, errors.New("short smb2 negotiate response")
	}
	message := frame[4:]
	if string(message[0:4]) != smb2Protocol || binary.LittleEndian.Uint16(message[12:]) != smb2CommandNegotiate {
		return nil, errors.New("not an smb2 negotiate response")
	}
	if binary.LittleEndian.Uint32(message[8:]) != 0 {
		return frame, nil
	}
	body := message[smb2HeaderSize:]
	if binary.LittleEndian.Uint16(body[58:]) != 0 {
		return frame, nil
	}
	offset := smb2HeaderSize + 64
	binary.LittleEndian.PutUint16(body[56:], uint16(offset))
	binary.LittleEndian.PutUint16(body[58:], uint16(len(smb2NegotiateBlob)))
	patched := append(append([]byte{}, frame...), smb2NegotiateBlob...)
	length := len(patched) - 4
	patched[1] = byte(length >> 16)
	patched[2] = byte(length >> 8)
	patched[3] = byte(length)
	return patched, nil
}
