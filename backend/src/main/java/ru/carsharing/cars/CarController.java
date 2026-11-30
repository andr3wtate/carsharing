package ru.carsharing.cars;

import java.math.BigDecimal;
import java.util.List;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.carsharing.api.ApiException;

@RestController
@RequestMapping("/api/cars")
class CarController {

    private final CarCatalog catalog;

    CarController(CarCatalog catalog) {
        this.catalog = catalog;
    }

    @GetMapping
    List<CarCatalog.CarSummary> available(
            @RequestParam(name = "brand", required = false)
            @Size(max = 100) @Pattern(regexp = "(?U)(?=.*\\S)[^\\p{Cc}]+") String brand,
            @RequestParam(name = "model", required = false)
            @Size(max = 100) @Pattern(regexp = "(?U)(?=.*\\S)[^\\p{Cc}]+") String model,
            @RequestParam(name = "maxPricePerMinute", required = false)
            @DecimalMin("0") @Digits(integer = 8, fraction = 2) BigDecimal maxPricePerMinute) {
        return catalog.available(brand == null ? null : brand.strip(), model == null ? null : model.strip(),
                maxPricePerMinute);
    }

    @GetMapping("/{carId}")
    CarCatalog.CarDetails details(@PathVariable("carId") @Positive long carId) {
        return catalog.details(carId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "CAR_NOT_FOUND", "Автомобиль не найден"));
    }
}
