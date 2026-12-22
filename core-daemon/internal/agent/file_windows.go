package agent

import (
	"errors"
	"os"
	"strings"
	"unsafe"

	"golang.org/x/sys/windows"
)

const localSystemSID = "S-1-5-18"

func privateSDDL(owner, sid string) (string, error) {
	// Always grant NT AUTHORITY\SYSTEM alongside the interactive user so
	// switching between user-mode core and HacBoxCoreService (LocalSystem)
	// never locks out private agent files, while Protected DACL (D:P) keeps
	// all other non-admin users completely excluded.
	var b strings.Builder
	b.WriteString("D:P(A;;FA;;;SY)")
	if owner != "" && !strings.EqualFold(owner, localSystemSID) {
		b.WriteString("(A;;FA;;;")
		b.WriteString(owner)
		b.WriteByte(')')
	}
	if sid != "" && !strings.EqualFold(sid, owner) && !strings.EqualFold(sid, localSystemSID) {
		target, err := windows.StringToSid(sid)
		if err != nil {
			return "", err
		}
		b.WriteString("(A;;FA;;;")
		b.WriteString(target.String())
		b.WriteByte(')')
	}
	return b.String(), nil
}

func privateFile(name, sid string) (*os.File, error) {
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return nil, err
	}
	acl, err := privateSDDL(user.User.Sid.String(), sid)
	if err != nil {
		return nil, err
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

func enableTokenPrivilege(name string) {
	var token windows.Token
	if err := windows.OpenProcessToken(windows.CurrentProcess(), windows.TOKEN_ADJUST_PRIVILEGES|windows.TOKEN_QUERY, &token); err != nil {
		return
	}
	defer token.Close()
	var luid windows.LUID
	pName, err := windows.UTF16PtrFromString(name)
	if err != nil {
		return
	}
	if err := windows.LookupPrivilegeValue(nil, pName, &luid); err != nil {
		return
	}
	tp := windows.Tokenprivileges{
		PrivilegeCount: 1,
		Privileges: [1]windows.LUIDAndAttributes{{
			Luid:       luid,
			Attributes: windows.SE_PRIVILEGE_ENABLED,
		}},
	}
	_ = windows.AdjustTokenPrivileges(token, false, &tp, 0, nil, nil)
}

// ensureServiceReadable repairs legacy user-mode private files created without
// an NT AUTHORITY\SYSTEM ACE when the process is running as LocalSystem.
func ensureServiceReadable(path string) error {
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil || !strings.EqualFold(user.User.Sid.String(), localSystemSID) {
		return os.ErrPermission
	}
	enableTokenPrivilege("SeTakeOwnershipPrivilege")
	enableTokenPrivilege("SeRestorePrivilege")

	ownerSID := ""
	if existing, err := windows.GetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, windows.OWNER_SECURITY_INFORMATION); err == nil && existing != nil {
		if o, _, err := existing.Owner(); err == nil && o != nil {
			ownerSID = o.String()
		}
	}
	acl, err := privateSDDL(ownerSID, "")
	if err != nil {
		return err
	}
	sd, err := windows.SecurityDescriptorFromString(acl)
	if err != nil {
		return err
	}
	dacl, _, err := sd.DACL()
	if err != nil || dacl == nil {
		return errors.New("missing DACL")
	}
	const flags = windows.DACL_SECURITY_INFORMATION | windows.PROTECTED_DACL_SECURITY_INFORMATION
	if err := windows.SetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, flags, nil, nil, dacl, nil); err == nil {
		return nil
	}
	// If WRITE_DAC was denied before taking ownership, temporarily assign SYSTEM as owner,
	// apply the protected DACL preserving the original user, then restore the original owner.
	sysSID, err := windows.StringToSid(localSystemSID)
	if err != nil {
		return err
	}
	if err := windows.SetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, windows.OWNER_SECURITY_INFORMATION, sysSID, nil, nil, nil); err != nil {
		return err
	}
	setErr := windows.SetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, flags, nil, nil, dacl, nil)
	if ownerSID != "" && !strings.EqualFold(ownerSID, localSystemSID) {
		if origSID, err := windows.StringToSid(ownerSID); err == nil {
			_ = windows.SetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, windows.OWNER_SECURITY_INFORMATION, origSID, nil, nil, nil)
		}
	}
	return setErr
}
