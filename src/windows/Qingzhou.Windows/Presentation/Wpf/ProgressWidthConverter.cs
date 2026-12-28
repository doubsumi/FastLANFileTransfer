using System.Globalization;
using System.Windows.Data;

namespace Qingzhou.Windows.Presentation.Wpf;

public sealed class ProgressWidthConverter : IMultiValueConverter
{
    public object Convert(object[] values, Type targetType, object? parameter, CultureInfo culture)
    {
        if (values.Length < 3 || values.Any(value => value is not double and not int and not long)) return 0d;
        var width = System.Convert.ToDouble(values[0], CultureInfo.InvariantCulture);
        var value = System.Convert.ToDouble(values[1], CultureInfo.InvariantCulture);
        var maximum = System.Convert.ToDouble(values[2], CultureInfo.InvariantCulture);
        return maximum > 0 ? Math.Max(0, Math.Min(width, width * value / maximum)) : 0d;
    }

    public object[] ConvertBack(object value, Type[] targetTypes, object? parameter, CultureInfo culture) => throw new NotSupportedException();
}
