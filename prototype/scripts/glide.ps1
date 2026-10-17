# Glide-types words on Gboard's English QWERTY layout (1080x2404 screen, keyboard raised) through the emulator console, which
# can inject a dense, timed touch path. `input motionevent` is too slow per point, and a Play image's SELinux policy stops the
# shell writing to the touchscreen device.
#
# Caution: the console's touch device reports itself as a stylus. After a few glides Gboard opens its stylus onboarding and then
# shows its handwriting toolbar instead of the keyboard in every field, surviving a restart of Gboard; rebooting the emulator
# clears it.
#
# Usage: prototype/scripts/glide.ps1 -Words hello,world [-Port 5554] [-StepMs 12]
param(
    [Parameter(Mandatory)] [string[]] $Words,
    [int] $Port = 5554,
    [int] $StepMs = 12,
    # How far below its usual place the keyboard sits; see gboard.sh.
    [int] $Dy = 32
)

$keys = @{}
function Add-Row([string] $Row, [int] $Left, [int] $Step, [int] $Top) {
    for ($i = 0; $i -lt $Row.Length; $i++) { $keys[[string]$Row[$i]] = @(($Left + $i * $Step), ($Top + $Dy)) }
}
Add-Row 'qwertyuiop' 58 107 1764
Add-Row 'asdfghjkl' 112 107 1906
Add-Row 'zxcvbnm' 217 107 2052

$client = [System.Net.Sockets.TcpClient]::new('127.0.0.1', $Port)
$stream = $client.GetStream()
$writer = [System.IO.StreamWriter]::new($stream)
$writer.AutoFlush = $true
$reader = [System.IO.StreamReader]::new($stream)
Start-Sleep -Milliseconds 200
while ($stream.DataAvailable) { [void]$reader.ReadLine() }
$token = (Get-Content (Join-Path $HOME '.emulator_console_auth_token') -Raw).Trim()
$writer.WriteLine("auth $token")
Start-Sleep -Milliseconds 200
while ($stream.DataAvailable) { [void]$reader.ReadLine() }

function Send-Touch([int] $X, [int] $Y, [int] $Buttons) {
    $writer.WriteLine("event mouse $X $Y 0 $Buttons")
    Start-Sleep -Milliseconds $StepMs
}

foreach ($word in $Words) {
    # The leading comma stops the pipeline flattening each [x, y] pair into the list.
    $points = @($word.ToCharArray() | ForEach-Object { , $keys[[string]$_] })
    $x = $points[0][0]; $y = $points[0][1]
    Send-Touch $x $y 1
    foreach ($p in $points | Select-Object -Skip 1) {
        $dist = [Math]::Sqrt([Math]::Pow($p[0] - $x, 2) + [Math]::Pow($p[1] - $y, 2))
        $steps = [Math]::Max(1, [int][Math]::Ceiling($dist / 25))
        for ($s = 1; $s -le $steps; $s++) {
            Send-Touch ([int]($x + ($p[0] - $x) * $s / $steps)) ([int]($y + ($p[1] - $y) * $s / $steps)) 1
        }
        # A short dwell on each key, as a finger slows at a corner.
        Send-Touch $p[0] $p[1] 1
        $x = $p[0]; $y = $p[1]
    }
    Send-Touch $x $y 0
    Start-Sleep -Milliseconds 600
}
$client.Close()
