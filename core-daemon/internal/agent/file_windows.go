package agent

import (
	"os"
	"unsafe"

	"golang.org/x/sys/windows"
)

func privateFile(name, sid string) (*os.File, error) {
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return nil, err
	}
	owner := user.User.Sid.String()
	acl := "D:P(A;;FA;;;" + owner + ")"
	if sid != "" && sid != owner {
		target, err := windows.StringToSid(sid)
		if err != nil {
			return nil, err
		}
		acl += "(A;;FA;;;" + target.String() + ")"
	}
	sd, err := windows.SecurityDescriptorFromString(acl)
	if err != nil {
		return nil, err
	}
	path, err := windows.UTF16PtrFromString(name)
	if err != nil {
		return nil, err
	}
	sa := windows.SecurityAttributes{SecurityDescriptor: sd}
	sa.Length = uint32(unsafe.Sizeof(sa))
	h, err := windows.CreateFile(path, windows.GENERIC_WRITE, 0, &sa, windows.CREATE_NEW, windows.FILE_ATTRIBUTE_NORMAL, 0)
	if err != nil {
		return nil, err
	}
	return os.NewFile(uintptr(h), name), nil
}
