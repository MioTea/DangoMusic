# Dango Music: Windows media keys through RegisterHotKey (no WH_KEYBOARD_LL hook, no focus stealing).
# Registers thread hotkeys only while the mod is active; emits toggle / next / prev on stdout.
$ErrorActionPreference = 'Stop'
$source = @'
using System;
using System.Runtime.InteropServices;
public static class DangoHotkeys {
    [StructLayout(LayoutKind.Sequential)]
    public struct MSG {
        public IntPtr hwnd;
        public uint message;
        public UIntPtr wParam;
        public IntPtr lParam;
        public uint time;
        public int ptX;
        public int ptY;
    }
    [DllImport("user32.dll", SetLastError = true)]
    public static extern bool RegisterHotKey(IntPtr hWnd, int id, uint fsModifiers, uint vk);
    [DllImport("user32.dll", SetLastError = true)]
    public static extern bool UnregisterHotKey(IntPtr hWnd, int id);
    [DllImport("user32.dll")]
    public static extern bool PeekMessage(out MSG lpMsg, IntPtr hWnd, uint wMsgFilterMin, uint wMsgFilterMax, uint wRemoveMsg);
}
'@
Add-Type -TypeDefinition $source -Language CSharp
$modifier = 0x4000
$keys = @(
    @{ Id = 1; Vk = 0xB3; Name = 'toggle' },
    @{ Id = 2; Vk = 0xB0; Name = 'next' },
    @{ Id = 3; Vk = 0xB1; Name = 'prev' }
)
$registered = 0
foreach ($k in $keys) {
    if ([DangoHotkeys]::RegisterHotKey([IntPtr]::Zero, [int]$k.Id, [uint32]$modifier, [uint32]$k.Vk)) {
        $registered++
    }
}
if ($registered -eq 0) { exit 3 }
try {
    $reader = New-Object System.IO.StreamReader([Console]::OpenStandardInput())
    $pending = $reader.ReadLineAsync()
    $msg = New-Object 'DangoHotkeys+MSG'
    while ($true) {
        while ([DangoHotkeys]::PeekMessage([ref]$msg, [IntPtr]::Zero, 0, 0, 1)) {
            if ([uint32]$msg.message -eq 0x0312) {
                $id = [int]$msg.wParam.ToUInt64()
                foreach ($k in $keys) {
                    if ($k.Id -eq $id) {
                        [Console]::Out.WriteLine($k.Name)
                        [Console]::Out.Flush()
                    }
                }
            }
        }
        if ($pending.IsCompleted) {
            $line = $pending.Result
            if ($line -eq $null) { break }
            $pending = $reader.ReadLineAsync()
        }
        Start-Sleep -Milliseconds 40
    }
} finally {
    foreach ($k in $keys) {
        [void][DangoHotkeys]::UnregisterHotKey([IntPtr]::Zero, [int]$k.Id)
    }
}
